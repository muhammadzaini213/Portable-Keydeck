//! KeyDeck PC server: turns phone messages into keyboard, mouse, touch and
//! gamepad input, and streams the PC screen and audio back to the phone.
//!
//! The desktop receiver runs it in-process ([`Server::start`] / [`Server::stop`]).
//!
//! HTTP on one port (8090 by default):
//!
//! * `/ws` - WebSocket: pairing handshake, then one encrypted JSON message per
//!   binary frame (see `secure.rs` and spec/protocol.md); one phone at a time
//! * `/status` - JSON status without the pairing token
//! * `/`, `/pair` - pairing page with a QR code (`/qr.png`), loopback only
//!
//! UDP on the same port answers discovery requests from paired phones
//! (`discovery.rs`).

pub mod actions;
pub mod audio;
#[cfg(any(windows, target_os = "macos", test))]
mod audio_native;
pub mod capture;
pub mod discovery;
pub mod display;
pub mod hub;
pub mod input;
pub mod net;
pub mod qr;
pub mod secure;
pub mod session;
pub mod stream;
pub mod util;
pub mod ws;

use std::collections::HashMap;
use std::io::{self, BufRead, BufReader, Read, Write};
use std::net::{Shutdown, SocketAddr, TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use actions::Actions;
use audio::{AudioRouter, AudioStreamer};
use display::DisplaySizer;
use input::Deck;
use stream::ScreenStreamer;
use util::{py_json_opt, py_json_str};

/// Receives the server's log lines.
pub type Logger = Arc<dyn Fn(&str) + Send + Sync>;

pub const DEFAULT_PORT: u16 = 8090;

pub struct Config {
    pub port: u16,
    pub bind: String,
    /// Create no input devices (protocol testing).
    pub dry_run: bool,
    /// Write the uinput events to this file instead of real devices.
    pub event_log: Option<PathBuf>,
    /// Pairing token; a random one is generated on start when `None`.
    pub token: Option<String>,
    /// What the phone may start on this PC; empty and off by default.
    pub actions: Arc<Actions>,
    pub log: Logger,
}

impl Config {
    pub fn new(port: u16, log: Logger) -> Config {
        Config {
            port,
            bind: "0.0.0.0".into(),
            dry_run: false,
            event_log: None,
            token: None,
            actions: Arc::default(),
            log,
        }
    }
}

/// A new random 128-bit pairing token as 32 lowercase hex characters.
pub fn generate_token() -> Result<String, String> {
    let mut bytes = [0u8; 16];
    getrandom::fill(&mut bytes).map_err(|e| format!("cannot generate pairing token: {e}"))?;
    let mut token = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        use std::fmt::Write as _;
        let _ = write!(token, "{byte:02x}");
    }
    Ok(token)
}

/// Everything a connection needs.
pub struct Services {
    pub deck: Deck,
    pub streamer: Arc<ScreenStreamer>,
    pub audio: AudioStreamer,
    pub router: Arc<AudioRouter>,
    pub display: DisplaySizer,
    pub actions: Arc<Actions>,
    pub log: Logger,
    pub dry_run: bool,
    /// Set while a phone holds the WebSocket; a second one is refused.
    phone_connected: AtomicBool,
}

/// Open HTTP connections beyond this are closed at once.
const MAX_CONNECTIONS: usize = 16;
/// The server pings the phone this often...
const PING_INTERVAL: Duration = Duration::from_secs(5);
/// ...and drops it after this long without any frame (pong included), so a
/// phone that vanished from the network frees its slot.
const IDLE_TIMEOUT: Duration = Duration::from_secs(15);

/// A phone must finish the pairing handshake within this time.
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(5);

/// An HTTP request head must arrive within this time, so idle connections do
/// not hold the few slots. Also how long a keep-alive connection may idle.
const REQUEST_TIMEOUT: Duration = Duration::from_secs(10);

/// The socket and the send key of one session.
struct Writer {
    stream: TcpStream,
    channel: secure::Channel,
}

impl Writer {
    fn send_sealed(&mut self, plaintext: &[u8]) -> io::Result<()> {
        let sealed = self
            .channel
            .seal(plaintext)
            .ok_or_else(|| io::Error::other("frame counter exhausted"))?;
        ws::send_frame(&mut self.stream, ws::OP_BINARY, &sealed)
    }
}

/// The one phone slot; released when dropped.
struct PhoneSlot<'a>(&'a AtomicBool);

impl<'a> PhoneSlot<'a> {
    fn claim(flag: &'a AtomicBool) -> Option<PhoneSlot<'a>> {
        flag.compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .ok()
            .map(|_| PhoneSlot(flag))
    }
}

impl Drop for PhoneSlot<'_> {
    fn drop(&mut self) {
        self.0.store(false, Ordering::SeqCst);
    }
}

struct Connections {
    next: AtomicU64,
    open: Mutex<HashMap<u64, (TcpStream, JoinHandle<()>)>>,
}

pub struct Server {
    services: Arc<Services>,
    port: u16,
    bind: String,
    token: String,
    shutdown: Arc<AtomicBool>,
    accept: Option<JoinHandle<()>>,
    discovery: Option<JoinHandle<()>>,
    connections: Arc<Connections>,
    stopped: bool,
}

impl Server {
    /// Open the input devices, bind the port and start serving.
    pub fn start(config: Config) -> Result<Server, String> {
        let log = config.log.clone();
        let addr = format!("{}:{}", config.bind, config.port);
        // Bind first: a busy port should not create devices or change audio.
        let listener =
            TcpListener::bind(&addr).map_err(|exc| format!("cannot listen on {addr}: {exc}"))?;
        let port = listener
            .local_addr()
            .map(|a| a.port())
            .unwrap_or(config.port);
        listener.set_nonblocking(true).map_err(|e| e.to_string())?;

        let token = match config.token.clone() {
            Some(token) if !token.is_empty() => token,
            _ => generate_token()?,
        };
        let token_raw =
            secure::token_bytes(&token).ok_or_else(|| "invalid pairing token".to_string())?;
        let accept_token = Arc::new(token.clone());

        let deck = Deck::open(config.dry_run, config.event_log.as_deref(), log.clone())?;
        let streamer = Arc::new(ScreenStreamer::detect(log.clone()));
        let router = Arc::new(AudioRouter::detect(log.clone()));
        let audio = AudioStreamer::new(router.clone());
        let resize_target = streamer.clone();
        let display = DisplaySizer::detect(
            log.clone(),
            Box::new(move |w, h| resize_target.set_screen(w, h)),
        );
        let services = Arc::new(Services {
            deck,
            streamer,
            audio,
            router,
            display,
            actions: config.actions.clone(),
            log: log.clone(),
            dry_run: config.dry_run,
            phone_connected: AtomicBool::new(false),
        });

        let shutdown = Arc::new(AtomicBool::new(false));
        let connections = Arc::new(Connections {
            next: AtomicU64::new(1),
            open: Mutex::new(HashMap::new()),
        });
        let accept = {
            let (services, shutdown, connections) =
                (services.clone(), shutdown.clone(), connections.clone());
            thread::Builder::new()
                .name("keydeck-accept".into())
                .spawn(move || {
                    accept_loop(
                        listener,
                        port,
                        services,
                        shutdown,
                        connections,
                        accept_token,
                    )
                })
                .map_err(|e| e.to_string())?
        };
        let discovery =
            discovery::spawn(&config.bind, port, token_raw, shutdown.clone(), log.clone());
        let server = Server {
            services,
            port,
            bind: config.bind,
            token,
            shutdown,
            accept: Some(accept),
            discovery,
            connections,
            stopped: false,
        };
        for line in server.banner() {
            log(&line);
        }
        Ok(server)
    }

    pub fn port(&self) -> u16 {
        self.port
    }

    pub fn token(&self) -> &str {
        &self.token
    }

    /// LAN URL with the pairing token, as encoded in the QR code.
    pub fn pairing_url(&self) -> String {
        net::pair_url_with_token(self.port, &self.token)
    }

    /// Status JSON for the local `/status` endpoint (never carries the token).
    pub fn status_json(&self) -> String {
        status_json(
            &self.services,
            self.port,
            &net::preferred_pair_url(self.port),
        )
    }

    /// Status JSON for the receiver window, whose pairing URL includes the token.
    pub fn receiver_status_json(&self) -> String {
        status_json(&self.services, self.port, &self.pairing_url())
    }

    fn banner(&self) -> Vec<String> {
        let s = &self.services;
        let rule = "=".repeat(62);
        let mut lines = vec![rule.clone(), " KeyDeck is ready".to_string()];
        if cfg!(target_os = "linux") {
            lines.push(format!(
                " Virtual keyboard : {} (udev)",
                input::KEYBOARD_NAME
            ));
            lines.push(format!(" Virtual mouse    : {} (udev)", input::MOUSE_NAME));
            lines.push(format!(
                " Virtual gamepad  : {} (udev)",
                input::GAMEPAD_NAME
            ));
        } else if cfg!(windows) {
            lines.push(" Virtual input    : Windows SendInput".into());
        } else {
            lines.push(" Virtual input    : macOS Quartz events".into());
        }
        if !cfg!(target_os = "linux") {
            lines.push(format!(
                " Virtual gamepad  : {}",
                s.deck.gamepad_name.unwrap_or("none")
            ));
        }
        lines.push(format!(" Screen stream    : {}", s.streamer.describe()));
        if let Some(encoder) = s.streamer.h264_encoder() {
            lines.push(format!(" H.264 stream     : ffmpeg {encoder}"));
        }
        lines.push(format!(" Audio stream     : {}", s.audio.describe()));
        lines.push(format!(" Phone-only audio : {}", s.router.describe()));
        lines.push(format!(" Display resize   : {}", s.display.describe()));
        if s.dry_run {
            lines.push(" Mode             : dry-run (no uinput devices)".into());
        }
        lines.push(format!(
            " Server           : http://{}:{}",
            self.bind, self.port
        ));
        lines.push(format!(" Pairing URL      : {}", self.pairing_url()));
        if self.discovery.is_some() {
            lines.push(format!(" Discovery        : UDP {}", self.port));
        }
        lines.push(format!(
            " Pairing page     : http://127.0.0.1:{}/pair",
            self.port
        ));
        let addresses = net::detect_ipv4_addresses();
        if !addresses.is_empty() {
            lines.push(" PC IP addresses (up):".into());
            for (iface, address) in addresses {
                lines.push(format!("   {iface:<12} http://{address}:{}", self.port));
            }
        }
        lines.push(rule);
        lines
    }

    /// Stop serving, close every connection, stop the streams, restore audio
    /// routing and the display mode, and remove the virtual devices.
    pub fn stop(&mut self) {
        if self.stopped {
            return;
        }
        self.stopped = true;
        self.shutdown.store(true, Ordering::SeqCst);
        if let Some(accept) = self.accept.take() {
            let _ = accept.join();
        }
        if let Some(discovery) = self.discovery.take() {
            let _ = discovery.join();
        }
        let open: Vec<_> = self.connections.open.lock().unwrap().drain().collect();
        for (_, (stream, _)) in &open {
            let _ = stream.shutdown(Shutdown::Both);
        }
        for (_, (_, handle)) in open {
            let _ = handle.join();
        }
        let s = &self.services;
        s.streamer.close();
        s.audio.close();
        s.display.close();
        s.router.close();
        s.deck.close();
        (s.log)("[deck] virtual devices removed. Bye.");
    }
}

impl Drop for Server {
    fn drop(&mut self) {
        self.stop();
    }
}

fn status_json(s: &Services, port: u16, pairing_url: &str) -> String {
    format!(
        "{{\"app\": \"keydeck\", \"port\": {port}, \"pairing_url\": {}, \"gamepad\": {}, \
         \"screen_stream\": {}, \"audio_stream\": {}, \"display\": {}, \"h264\": {}}}",
        py_json_str(pairing_url),
        py_json_opt(s.deck.gamepad_name),
        py_json_str(&s.streamer.describe()),
        py_json_str(&s.audio.describe()),
        py_json_str(&s.display.describe()),
        py_json_opt(s.streamer.h264_encoder()),
    )
}

fn accept_loop(
    listener: TcpListener,
    port: u16,
    services: Arc<Services>,
    shutdown: Arc<AtomicBool>,
    connections: Arc<Connections>,
    token: Arc<String>,
) {
    while !shutdown.load(Ordering::SeqCst) {
        match listener.accept() {
            Ok((stream, peer)) => {
                let _ = stream.set_nonblocking(false);
                let _ = stream.set_nodelay(true);
                let Ok(registry_copy) = stream.try_clone() else {
                    continue;
                };
                let id = connections.next.fetch_add(1, Ordering::Relaxed);
                let (services, conns, stop, token) = (
                    services.clone(),
                    connections.clone(),
                    shutdown.clone(),
                    token.clone(),
                );
                let mut open = connections.open.lock().unwrap();
                if open.len() >= MAX_CONNECTIONS {
                    let _ = stream.shutdown(Shutdown::Both);
                    continue;
                }
                let handle = thread::Builder::new()
                    .name("keydeck-conn".into())
                    .spawn(move || {
                        let _ = handle_connection(stream, peer, port, &services, &stop, &token);
                        conns.open.lock().unwrap().remove(&id);
                    });
                if let Ok(handle) = handle {
                    open.insert(id, (registry_copy, handle));
                }
                // Reap finished threads' entries is done by each thread itself.
            }
            Err(exc) if exc.kind() == io::ErrorKind::WouldBlock => {
                thread::sleep(Duration::from_millis(50))
            }
            Err(_) => thread::sleep(Duration::from_millis(50)),
        }
    }
}

struct Request {
    method: String,
    path: String,
    version: String,
    headers: Vec<(String, String)>,
}

impl Request {
    fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(name))
            .map(|(_, v)| v.as_str())
    }

    /// Addressed to this PC by a loopback name. A web page that points its own
    /// domain at 127.0.0.1 still sends that domain here.
    fn has_loopback_host(&self) -> bool {
        let host = self.header("Host").unwrap_or("");
        let name = match host.rsplit_once(':') {
            Some((name, port)) if port.bytes().all(|b| b.is_ascii_digit()) => name,
            _ => host,
        };
        name.eq_ignore_ascii_case("localhost") || name == "127.0.0.1" || name == "[::1]"
    }

    fn keep_alive(&self) -> bool {
        let connection = self.header("Connection").unwrap_or("").to_ascii_lowercase();
        if self.version == "HTTP/1.1" {
            !connection.contains("close")
        } else {
            connection.contains("keep-alive")
        }
    }
}

/// Read one request head; `None` on EOF or garbage.
fn read_request(reader: &mut impl BufRead) -> Option<Request> {
    let mut line = String::new();
    let mut total = 0usize;
    loop {
        line.clear();
        let n = reader.by_ref().take(8192).read_line(&mut line).ok()?;
        if n == 0 {
            return None;
        }
        if !line.trim().is_empty() {
            break;
        }
    }
    let mut parts = line.split_whitespace();
    let method = parts.next()?.to_string();
    let path = parts.next()?.to_string();
    let version = parts.next().unwrap_or("HTTP/1.0").to_string();
    let mut headers = Vec::new();
    loop {
        let mut header = String::new();
        let n = reader.by_ref().take(8192).read_line(&mut header).ok()?;
        total += n;
        if n == 0 || total > 65536 {
            return None;
        }
        let header = header.trim_end_matches(['\r', '\n']);
        if header.is_empty() {
            break;
        }
        if let Some((k, v)) = header.split_once(':') {
            headers.push((k.trim().to_string(), v.trim().to_string()));
        }
    }
    Some(Request {
        method,
        path,
        version,
        headers,
    })
}

fn send_bytes(
    out: &mut impl Write,
    status: u16,
    content_type: &str,
    body: &[u8],
    keep_alive: bool,
) -> io::Result<()> {
    let reason = match status {
        200 => "OK",
        204 => "No Content",
        400 => "Bad Request",
        401 => "Unauthorized",
        403 => "Forbidden",
        404 => "Not Found",
        501 => "Not Implemented",
        503 => "Service Unavailable",
        _ => "",
    };
    let head = format!(
        "HTTP/1.1 {status} {reason}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\n\
         Cache-Control: no-store\r\n{}\r\n",
        body.len(),
        if keep_alive {
            ""
        } else {
            "Connection: close\r\n"
        },
    );
    out.write_all(head.as_bytes())?;
    out.write_all(body)?;
    out.flush()
}

/// Blocking reads that give up once the server stops. Closing a cloned
/// socket does not wake a blocked read on every OS (Windows), so reads wake
/// up every 200 ms to check the flag.
struct StopRead {
    stream: TcpStream,
    stop: Arc<AtomicBool>,
    /// While set, reads fail once this moment has passed (request and
    /// handshake limits), also when the peer keeps sending slowly.
    deadline: Option<Instant>,
}

impl Read for StopRead {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        loop {
            if self.deadline.is_some_and(|d| Instant::now() >= d) {
                return Err(io::Error::new(io::ErrorKind::TimedOut, "too slow"));
            }
            match self.stream.read(buf) {
                Err(e)
                    if matches!(
                        e.kind(),
                        io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut
                    ) =>
                {
                    if self.stop.load(Ordering::SeqCst) {
                        return Err(io::Error::new(
                            io::ErrorKind::ConnectionAborted,
                            "server stopped",
                        ));
                    }
                }
                other => return other,
            }
        }
    }
}

fn query_param<'a>(target: &'a str, name: &str) -> Option<&'a str> {
    let (_, query) = target.split_once('?')?;
    for part in query.split('&') {
        if let Some((key, value)) = part.split_once('=') {
            if key == name {
                return Some(value);
            }
        }
    }
    None
}

fn handle_connection(
    stream: TcpStream,
    peer: SocketAddr,
    port: u16,
    services: &Arc<Services>,
    stop: &Arc<AtomicBool>,
    token: &str,
) -> io::Result<()> {
    let read_half = stream.try_clone()?;
    read_half.set_read_timeout(Some(Duration::from_millis(200)))?;
    let mut reader = BufReader::new(StopRead {
        stream: read_half,
        stop: stop.clone(),
        deadline: None,
    });
    let mut writer = stream;
    // A peer that stops reading must not stall this or the stream threads.
    let _ = writer.set_write_timeout(Some(Duration::from_secs(10)));
    loop {
        reader.get_mut().deadline = Some(Instant::now() + REQUEST_TIMEOUT);
        let Some(request) = read_request(&mut reader) else {
            return Ok(());
        };
        reader.get_mut().deadline = None;
        let keep_alive = request.keep_alive();
        if request.method != "GET" {
            send_bytes(
                &mut writer,
                501,
                "text/plain; charset=utf-8",
                b"unsupported method",
                false,
            )?;
            return Ok(());
        }
        // Browsers add Origin to WebSockets and cross-site requests. The app
        // never does, and no web page has business here.
        if request.header("Origin").is_some() {
            (services.log)(&format!("[http] refused a web page's request from {}", peer.ip()));
            send_bytes(
                &mut writer,
                403,
                "text/plain; charset=utf-8",
                b"web pages may not use KeyDeck",
                false,
            )?;
            return Ok(());
        }
        let path = request.path.split('?').next().unwrap_or("");
        // The pairing page holds the token. A browser on this PC also connects
        // from loopback, so the name it asked for has to be ours as well.
        let local = peer.ip().is_loopback() && request.has_loopback_host();
        match path {
            "/" | "/index.html" | "/pair" if local => send_bytes(
                &mut writer,
                200,
                "text/html; charset=utf-8",
                pair_page(port, token).as_bytes(),
                keep_alive,
            )?,
            "/" | "/index.html" | "/pair" => send_bytes(
                &mut writer,
                403,
                "text/plain; charset=utf-8",
                b"pairing page is available on the PC only",
                keep_alive,
            )?,
            "/status" => send_bytes(
                &mut writer,
                200,
                "application/json; charset=utf-8",
                status_json(services, port, &net::preferred_pair_url(port)).as_bytes(),
                keep_alive,
            )?,
            "/qr.png" if local => match qr::png(&net::pair_url_with_token(port, token)) {
                Some(png) => send_bytes(&mut writer, 200, "image/png", &png, keep_alive)?,
                None => send_bytes(
                    &mut writer,
                    503,
                    "text/plain; charset=utf-8",
                    b"QR code unavailable.",
                    keep_alive,
                )?,
            },
            "/qr.png" => send_bytes(
                &mut writer,
                403,
                "text/plain; charset=utf-8",
                b"pairing QR is available on the PC only",
                keep_alive,
            )?,
            "/favicon.ico" => send_bytes(&mut writer, 204, "image/x-icon", b"", keep_alive)?,
            "/ws" => {
                // Up to v1.0 the phone sent the token in the URL, in clear.
                // Those apps cannot do the encrypted handshake: tell them.
                if query_param(&request.path, "t").is_some() {
                    (services.log)(&format!(
                        "[ws] refused {}: old KeyDeck app, update it on the phone",
                        peer.ip()
                    ));
                    send_bytes(
                        &mut writer,
                        426,
                        "text/plain; charset=utf-8",
                        b"update the KeyDeck app on the phone",
                        false,
                    )?;
                    return Ok(());
                }
                return websocket(&request, reader, writer, peer, services, token);
            }
            _ => send_bytes(
                &mut writer,
                404,
                "text/plain; charset=utf-8",
                b"not found",
                keep_alive,
            )?,
        }
        if !keep_alive {
            return Ok(());
        }
    }
}

fn pair_page(port: u16, token: &str) -> String {
    let url = net::pair_url_with_token(port, token);
    let stamp = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    format!(
        r##"<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta http-equiv="refresh" content="5">
<title>KeyDeck Pairing</title>
<style>
  body {{ margin:0; min-height:100vh; display:flex; align-items:center; justify-content:center;
          background:radial-gradient(circle at 30% 20%, #2d2d2d 0%, #1b1b1b 60%);
          color:#f2f2f2; font-family:"Segoe UI", system-ui, sans-serif; }}
  .box {{ text-align:center; padding:30px 34px; border:1px solid #3a3a3a;
          border-radius:22px; background:#2d2d2dee; box-shadow:0 18px 40px #0007; }}
  h1 {{ margin:0 0 4px; font-size:22px; letter-spacing:.14em; text-transform:uppercase; color:#fed001; }}
  p {{ margin:6px 0 16px; color:#b5b5b5; font-size:14px; }}
  img {{ width:min(340px, 70vw); height:auto; image-rendering:pixelated;
         background:#fff; padding:10px; border-radius:14px; }}
  code {{ display:inline-block; margin-top:14px; padding:8px 14px; border-radius:10px;
          background:#1b1b1b; color:#fed001; font-size:16px; }}
</style>
</head>
<body>
  <div class="box">
    <h1>KeyDeck</h1>
    <p>Scan with the KeyDeck Android app, or paste the URL into it.</p>
    <img src="/qr.png?ts={stamp}" alt="Pairing QR code">
    <br><code>{url}</code>
  </div>
</body>
</html>"##
    )
}

/// What the encrypted handshake gives a connection.
enum Handshake {
    /// The session keys and the receiver's proof to send back.
    Ok(secure::Session, [u8; secure::MAC_LEN]),
    /// Closed already (wrong token, garbage, timeout); nothing more to do.
    Failed,
}

/// Protocol v2 handshake (see `secure.rs`): prove the token without sending
/// it, then derive the session keys. `Err` means the socket failed.
fn handshake(
    reader: &mut BufReader<StopRead>,
    writer: &mut TcpStream,
    token: &[u8; 16],
    peer: &str,
    services: &Services,
) -> io::Result<Handshake> {
    let ns = secure::random_nonce().map_err(io::Error::other)?;
    let mut hello = secure::SERVER_HELLO.to_vec();
    hello.extend_from_slice(&ns);
    ws::send_frame(writer, ws::OP_BINARY, &hello)?;

    reader.get_mut().deadline = Some(Instant::now() + HANDSHAKE_TIMEOUT);
    let reply = ws::recv_frame(reader);
    reader.get_mut().deadline = None;
    let expected_len = secure::CLIENT_AUTH.len() + secure::NONCE_LEN + secure::MAC_LEN;
    let auth = match reply {
        Some((ws::OP_BINARY, payload))
            if payload.len() == expected_len && payload.starts_with(secure::CLIENT_AUTH) =>
        {
            payload
        }
        _ => {
            (services.log)(&format!("[ws] dropped {peer}: no pairing handshake"));
            let _ = ws::send_frame(
                writer,
                ws::OP_CLOSE,
                &ws::close_payload(1002, "pairing handshake expected"),
            );
            return Ok(Handshake::Failed);
        }
    };
    let nc = &auth[4..4 + secure::NONCE_LEN];
    let proof = &auth[4 + secure::NONCE_LEN..];
    if !secure::mac_eq(proof, &secure::client_mac(token, &ns, nc)) {
        (services.log)(&format!("[ws] rejected client from {peer} (bad pairing token)"));
        let _ = ws::send_frame(
            writer,
            ws::OP_CLOSE,
            &ws::close_payload(secure::CLOSE_BAD_TOKEN, "pairing token rejected"),
        );
        return Ok(Handshake::Failed);
    }
    Ok(Handshake::Ok(
        secure::Session::server(token, &ns, nc),
        secure::server_mac(token, &ns, nc),
    ))
}

fn websocket(
    request: &Request,
    mut reader: BufReader<StopRead>,
    mut writer: TcpStream,
    peer: SocketAddr,
    services: &Arc<Services>,
    token: &str,
) -> io::Result<()> {
    let key = request.header("Sec-WebSocket-Key").unwrap_or("");
    let upgrade = request.header("Upgrade").unwrap_or("").to_ascii_lowercase();
    if key.is_empty() || upgrade != "websocket" {
        return send_bytes(
            &mut writer,
            400,
            "text/plain; charset=utf-8",
            b"bad websocket request",
            false,
        );
    }
    let Some(token) = secure::token_bytes(token) else {
        return send_bytes(&mut writer, 500, "text/plain; charset=utf-8", b"bad token", false);
    };
    let response = format!(
        "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\
         Sec-WebSocket-Accept: {}\r\n\r\n",
        ws::accept_key(key)
    );
    writer.write_all(response.as_bytes())?;

    let peer = peer.ip().to_string();
    let (session, server_proof) =
        match handshake(&mut reader, &mut writer, &token, &peer, services)? {
            Handshake::Ok(session, proof) => (session, proof),
            Handshake::Failed => return Ok(()),
        };
    // Only a phone that proved the token takes the slot, so devices without
    // it cannot lock the owner out.
    let Some(slot) = PhoneSlot::claim(&services.phone_connected) else {
        (services.log)(&format!("[ws] refused {peer}: another phone is connected"));
        let _ = ws::send_frame(
            &mut writer,
            ws::OP_CLOSE,
            &ws::close_payload(secure::CLOSE_BUSY, "another phone is connected"),
        );
        return Ok(());
    };
    let secure::Session {
        send: send_channel,
        recv: mut recv_channel,
    } = session;
    let mut proof = secure::SERVER_PROOF.to_vec();
    proof.extend_from_slice(&server_proof);
    ws::send_frame(&mut writer, ws::OP_BINARY, &proof)?;

    (services.log)(&format!("[ws] client connected from {peer} (encrypted)"));
    services.deck.release_all();

    // The socket and the send key share one lock, so frames leave in the
    // order of their counters.
    let out = Arc::new(Mutex::new(Writer {
        stream: writer,
        channel: send_channel,
    }));
    let send_out = out.clone();
    let send: hub::SendFn = Arc::new(move |text: &str| {
        let mut out = send_out.lock().unwrap_or_else(|p| p.into_inner());
        out.send_sealed(text.as_bytes())
    });
    let mut client = session::Client::new(services.clone(), send);

    // Keep-alive: ping regularly and cut the connection when nothing came
    // back for IDLE_TIMEOUT (the phone left the network without closing).
    let started = Instant::now();
    let last_seen = Arc::new(AtomicU64::new(0));
    let done = Arc::new(AtomicBool::new(false));
    let pinger = {
        let (out, last_seen, done) = (out.clone(), last_seen.clone(), done.clone());
        thread::Builder::new()
            .name("keydeck-ping".into())
            .spawn(move || {
                let mut next_ping = PING_INTERVAL;
                while !done.load(Ordering::SeqCst) {
                    thread::sleep(Duration::from_millis(100));
                    let now = started.elapsed();
                    let idle = now.saturating_sub(Duration::from_millis(
                        last_seen.load(Ordering::SeqCst),
                    ));
                    let mut out = out.lock().unwrap_or_else(|p| p.into_inner());
                    if idle > IDLE_TIMEOUT {
                        let _ = out.stream.shutdown(Shutdown::Both);
                        break;
                    }
                    if now >= next_ping {
                        next_ping = now + PING_INTERVAL;
                        let _ = ws::send_frame(&mut out.stream, ws::OP_PING, b"");
                    }
                }
            })
            .ok()
    };

    while let Some((opcode, payload)) = ws::recv_frame(&mut reader) {
        last_seen.store(started.elapsed().as_millis() as u64, Ordering::SeqCst);
        match opcode {
            ws::OP_CLOSE => {
                let mut out = out.lock().unwrap_or_else(|p| p.into_inner());
                let _ = ws::send_frame(&mut out.stream, ws::OP_CLOSE, b"");
                break;
            }
            ws::OP_PING => {
                let mut out = out.lock().unwrap_or_else(|p| p.into_inner());
                if ws::send_frame(&mut out.stream, ws::OP_PONG, &payload).is_err() {
                    break;
                }
            }
            ws::OP_BINARY => {
                // A frame that does not open (modified, replayed, dropped or
                // out of order) ends the session.
                let Some(plain) = recv_channel.open(&payload) else {
                    (services.log)(&format!("[ws] closing {peer}: frame failed to decrypt"));
                    let mut out = out.lock().unwrap_or_else(|p| p.into_inner());
                    let _ = ws::send_frame(
                        &mut out.stream,
                        ws::OP_CLOSE,
                        &ws::close_payload(1008, "bad frame"),
                    );
                    break;
                };
                if let Ok(text) = std::str::from_utf8(&plain) {
                    client.handle(text);
                }
            }
            ws::OP_TEXT => {
                // Plain text is never accepted on an encrypted session.
                (services.log)(&format!("[ws] closing {peer}: unencrypted frame"));
                let mut out = out.lock().unwrap_or_else(|p| p.into_inner());
                let _ = ws::send_frame(
                    &mut out.stream,
                    ws::OP_CLOSE,
                    &ws::close_payload(1008, "encrypted frames only"),
                );
                break;
            }
            _ => {}
        }
    }
    done.store(true, Ordering::SeqCst);
    if let Some(pinger) = pinger {
        let _ = pinger.join();
    }
    drop(client);
    services.deck.release_all();
    // Free the slot before the socket closes, so a phone that reconnects
    // right after seeing the close is not refused.
    drop(slot);
    (services.log)(&format!("[ws] client disconnected ({peer})"));
    Ok(())
}
