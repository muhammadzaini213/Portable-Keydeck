//! Replays tests/protocol/messages.jsonl against the in-process server and
//! compares the input events with tests/protocol/expected-events.txt, which
//! was recorded from the original Python server (tests/protocol/parity.py).
//! Also checks /status and that stop() frees the port.

use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream, UdpSocket};
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use keydeck_server::actions::{ActionSet, Actions};
use keydeck_server::{discovery, secure, Config, Logger, Server};

fn protocol_dir() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../../tests/protocol")
}

fn free_port() -> u16 {
    TcpListener::bind("127.0.0.1:0")
        .unwrap()
        .local_addr()
        .unwrap()
        .port()
}

/// Start a dry-run server on a free loopback port. Tests run in parallel and
/// a port from `free_port` can be taken before the server binds it, so a
/// busy port is retried with another one.
fn start_server(event_log: Option<PathBuf>) -> (Server, u16) {
    start_server_with(event_log, Arc::default(), Arc::new(|_| {}))
}

fn start_server_with(
    event_log: Option<PathBuf>,
    actions: Arc<Actions>,
    log: Logger,
) -> (Server, u16) {
    for _ in 0..20 {
        let port = free_port();
        let mut config = Config::new(port, log.clone());
        config.actions = actions.clone();
        config.bind = "127.0.0.1".into();
        config.dry_run = true;
        config.event_log = event_log.clone();
        match Server::start(config) {
            Ok(server) => return (server, port),
            Err(err) if err.contains("cannot listen") => continue,
            Err(err) => panic!("server starts: {err}"),
        }
    }
    panic!("no free port after 20 tries");
}

fn http_get(port: u16, path: &str) -> String {
    http_get_with(port, path, "Host: localhost\r\n")
}

fn http_get_with(port: u16, path: &str, headers: &str) -> String {
    let mut stream = TcpStream::connect(("127.0.0.1", port)).unwrap();
    stream
        .set_read_timeout(Some(Duration::from_secs(5)))
        .unwrap();
    write!(
        stream,
        "GET {path} HTTP/1.1\r\n{headers}Connection: close\r\n\r\n"
    )
    .unwrap();
    let mut response = Vec::new();
    stream.read_to_end(&mut response).unwrap();
    String::from_utf8_lossy(&response).into_owned()
}

/// WebSocket upgrade on `/ws`; returns the stream after the 101 response.
fn upgrade(port: u16, target: &str) -> TcpStream {
    let mut stream = TcpStream::connect(("127.0.0.1", port)).unwrap();
    stream
        .set_read_timeout(Some(Duration::from_secs(10)))
        .unwrap();
    write!(
        stream,
        "GET {target} HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\
         Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n"
    )
    .unwrap();
    let mut head = Vec::new();
    let mut byte = [0u8; 1];
    while !head.ends_with(b"\r\n\r\n") {
        stream.read_exact(&mut byte).unwrap();
        head.push(byte[0]);
    }
    let head = String::from_utf8(head).unwrap();
    assert!(head.starts_with("HTTP/1.1 101"), "{head}");
    assert!(
        head.contains("Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo="),
        "{head}"
    );
    stream
}

fn send_raw(stream: &mut TcpStream, opcode: u8, payload: &[u8]) {
    let mask = [0x12u8, 0x34, 0x56, 0x78];
    let mut frame = vec![0x80 | opcode];
    if payload.len() < 126 {
        frame.push(0x80 | payload.len() as u8);
    } else {
        frame.push(0x80 | 126);
        frame.extend_from_slice(&(payload.len() as u16).to_be_bytes());
    }
    frame.extend_from_slice(&mask);
    frame.extend(payload.iter().enumerate().map(|(i, b)| b ^ mask[i % 4]));
    stream.write_all(&frame).unwrap();
}

/// Next frame that is not a keep-alive ping.
fn read_raw(stream: &mut TcpStream) -> (u8, Vec<u8>) {
    loop {
        let mut head = [0u8; 2];
        stream.read_exact(&mut head).unwrap();
        let mut len = (head[1] & 0x7F) as usize;
        if len == 126 {
            let mut ext = [0u8; 2];
            stream.read_exact(&mut ext).unwrap();
            len = u16::from_be_bytes(ext) as usize;
        } else if len == 127 {
            let mut ext = [0u8; 8];
            stream.read_exact(&mut ext).unwrap();
            len = u64::from_be_bytes(ext) as usize;
        }
        let mut payload = vec![0u8; len];
        stream.read_exact(&mut payload).unwrap();
        if head[0] & 0x0F != 0x9 {
            return (head[0] & 0x0F, payload);
        }
    }
}

/// Close code of a close frame.
fn close_code(frame: &(u8, Vec<u8>)) -> u16 {
    assert_eq!(frame.0, 0x8, "expected a close frame, got opcode {}", frame.0);
    u16::from_be_bytes([frame.1[0], frame.1[1]])
}

/// Sends the client's half of the pairing handshake with `token`; returns
/// the server nonce, the client nonce and the server's reply frame.
fn start_handshake(stream: &mut TcpStream, token: &str) -> ([u8; 16], [u8; 16], (u8, Vec<u8>)) {
    let (op, hello) = read_raw(stream);
    assert_eq!(op, 0x2);
    assert_eq!(&hello[..4], secure::SERVER_HELLO);
    let ns: [u8; 16] = hello[4..].try_into().unwrap();
    let nc = [7u8; 16];
    let key = secure::token_bytes(token).unwrap();
    let mut auth = secure::CLIENT_AUTH.to_vec();
    auth.extend_from_slice(&nc);
    auth.extend_from_slice(&secure::client_mac(&key, &ns, &nc));
    send_raw(stream, 0x2, &auth);
    let reply = read_raw(stream);
    (ns, nc, reply)
}

/// An encrypted phone session.
struct Ws {
    stream: TcpStream,
    session: secure::Session,
}

impl Ws {
    fn connect(port: u16, token: &str) -> Ws {
        let mut stream = upgrade(port, "/ws?v=2");
        let (ns, nc, (op, proof)) = start_handshake(&mut stream, token);
        assert_eq!(op, 0x2, "handshake refused: {proof:?}");
        assert_eq!(&proof[..4], secure::SERVER_PROOF);
        let key = secure::token_bytes(token).unwrap();
        assert!(secure::mac_eq(&proof[4..], &secure::server_mac(&key, &ns, &nc)));
        Ws {
            stream,
            session: secure::Session::client(&key, &ns, &nc),
        }
    }

    fn send_json(&mut self, text: &str) {
        let sealed = self.session.send.seal(text.as_bytes()).unwrap();
        send_raw(&mut self.stream, 0x2, &sealed);
    }

    fn read_json(&mut self) -> serde_json::Value {
        let (op, payload) = read_raw(&mut self.stream);
        assert_eq!(op, 0x2);
        serde_json::from_slice(&self.session.recv.open(&payload).unwrap()).unwrap()
    }

    fn close(mut self) {
        send_raw(&mut self.stream, 0x8, b"");
        let opcode = loop {
            let (opcode, _) = read_raw(&mut self.stream);
            if opcode != 0x2 {
                break opcode;
            }
        };
        assert_eq!(opcode, 0x8);
    }
}

fn wait_stable(path: &PathBuf) -> String {
    let deadline = Instant::now() + Duration::from_secs(10);
    let mut last = String::from("\u{0}");
    let mut since = Instant::now();
    while Instant::now() < deadline {
        let now = std::fs::read_to_string(path).unwrap_or_default();
        if now != last {
            last = now;
            since = Instant::now();
        } else if since.elapsed() > Duration::from_millis(400) {
            break;
        }
        thread::sleep(Duration::from_millis(50));
    }
    last
}

#[test]
fn replay_matches_python_server_events() {
    let dir = protocol_dir();
    let messages = std::fs::read_to_string(dir.join("messages.jsonl"))
        .unwrap()
        .replace("\r\n", "\n");
    // Tolerate a CRLF checkout on Windows.
    let expected = std::fs::read_to_string(dir.join("expected-events.txt"))
        .unwrap()
        .replace("\r\n", "\n");
    let log_path = std::env::temp_dir().join(format!("keydeck-events-{}.txt", std::process::id()));

    let (mut server, port) = start_server(Some(log_path.clone()));
    let token = server.token().to_string();
    assert_eq!(token.len(), 32, "pairing token is 128-bit hex");

    let status = http_get(port, "/status");
    assert!(status.starts_with("HTTP/1.1 200"), "{status}");
    let body = status.split("\r\n\r\n").nth(1).unwrap();
    assert!(!body.contains(&token), "/status must not leak the pairing token");
    let json: serde_json::Value = serde_json::from_str(body).unwrap();
    let keys: Vec<&str> = json
        .as_object()
        .unwrap()
        .keys()
        .map(String::as_str)
        .collect();
    let mut sorted = vec![
        "app",
        "audio_stream",
        "display",
        "gamepad",
        "h264",
        "pairing_url",
        "port",
        "screen_stream",
    ];
    sorted.sort();
    assert_eq!(keys, sorted, "status keys");
    assert!(
        body.starts_with(&format!(
            "{{\"app\": \"keydeck\", \"port\": {port}, \"pairing_url\": "
        )),
        "{body}"
    );
    let pair = http_get(port, "/pair");
    assert!(pair.contains("/qr.png?ts="));
    assert!(pair.contains(&format!("?t={token}")), "{pair}");
    assert!(http_get(port, "/qr.png").contains("image/png"));
    assert!(http_get(port, "/nope").starts_with("HTTP/1.1 404"));

    let mut ws = Ws::connect(port, &token);
    for line in messages.lines().filter(|l| !l.trim().is_empty()) {
        if line == "#reconnect" {
            ws.close();
            wait_stable(&log_path);
            ws = Ws::connect(port, &token);
            continue;
        }
        ws.send_json(line);
    }
    send_raw(&mut ws.stream, 0x9, b"hi");
    let (opcode, payload) = read_raw(&mut ws.stream);
    assert_eq!((opcode, payload.as_slice()), (0xA, &b"hi"[..]));
    ws.close();
    let events = wait_stable(&log_path);
    assert_eq!(events, expected, "events differ from the Python server's");

    server.stop();
    // The port is free again and nothing answers.
    assert!(TcpStream::connect(("127.0.0.1", port)).is_err());
    TcpListener::bind(("127.0.0.1", port)).expect("port released after stop");
    let _ = std::fs::remove_file(log_path);
}

#[test]
fn stop_closes_open_connections() {
    let (mut server, port) = start_server(None);
    let token = server.token().to_string();
    let mut ws = Ws::connect(port, &token);
    ws.send_json(r#"{"t":"k","c":30,"d":1}"#);
    let started = Instant::now();
    server.stop();
    assert!(
        started.elapsed() < Duration::from_secs(5),
        "stop took {:?}",
        started.elapsed()
    );
    let mut buf = [0u8; 16];
    assert!(
        matches!(ws.stream.read(&mut buf), Ok(0) | Err(_)),
        "connection still open after stop"
    );
}

fn test_server() -> (Server, u16, String) {
    let (server, port) = start_server(None);
    let token = server.token().to_string();
    (server, port, token)
}

/// Full HTTP response to a WebSocket request that is refused before the upgrade.
fn http_refusal(port: u16, target: &str) -> String {
    let mut stream = TcpStream::connect(("127.0.0.1", port)).unwrap();
    stream
        .set_read_timeout(Some(Duration::from_secs(5)))
        .unwrap();
    write!(
        stream,
        "GET {target} HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\
         Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n"
    )
    .unwrap();
    let mut response = String::new();
    let _ = stream.read_to_string(&mut response);
    response
}

#[test]
fn old_apps_that_send_the_token_in_the_url_are_refused() {
    let (mut server, port, token) = test_server();
    for target in [format!("/ws?t={token}"), "/ws?t=".to_string()] {
        let response = http_refusal(port, &target);
        assert!(response.starts_with("HTTP/1.1 426"), "{target}: {response}");
        assert!(!response.contains("101 Switching Protocols"), "{response}");
    }
    server.stop();
}

#[test]
fn wrong_token_is_rejected_in_the_handshake() {
    let (mut server, port, _) = test_server();
    for wrong in ["00000000000000000000000000000000", "ffffffffffffffffffffffffffffffff"] {
        let mut stream = upgrade(port, "/ws?v=2");
        let (_, _, reply) = start_handshake(&mut stream, wrong);
        assert_eq!(close_code(&reply), secure::CLOSE_BAD_TOKEN);
    }
    server.stop();
}

#[test]
fn garbage_or_silence_instead_of_the_handshake_closes() {
    let (mut server, port, _) = test_server();
    let mut stream = upgrade(port, "/ws");
    let (op, _) = read_raw(&mut stream);
    assert_eq!(op, 0x2);
    send_raw(&mut stream, 0x1, br#"{"t":"k","c":30,"d":1}"#);
    assert_eq!(close_code(&read_raw(&mut stream)), 1002);

    let mut stream = upgrade(port, "/ws");
    let started = Instant::now();
    let _hello = read_raw(&mut stream);
    assert_eq!(close_code(&read_raw(&mut stream)), 1002);
    assert!(started.elapsed() < Duration::from_secs(8), "{:?}", started.elapsed());
    server.stop();
}

#[test]
fn plaintext_and_tampered_frames_end_the_session() {
    let (mut server, port, token) = test_server();
    let mut ws = Ws::connect(port, &token);
    send_raw(&mut ws.stream, 0x1, br#"{"t":"reset"}"#);
    assert_eq!(close_code(&read_raw(&mut ws.stream)), 1008);

    let mut ws = connect_retrying(port, &token);
    let mut sealed = ws.session.send.seal(br#"{"t":"reset"}"#).unwrap();
    sealed[3] ^= 0x40;
    send_raw(&mut ws.stream, 0x2, &sealed);
    assert_eq!(close_code(&read_raw(&mut ws.stream)), 1008);

    // A replayed frame (valid once) is rejected the second time.
    let mut ws = connect_retrying(port, &token);
    let sealed = ws.session.send.seal(br#"{"t":"reset"}"#).unwrap();
    send_raw(&mut ws.stream, 0x2, &sealed);
    send_raw(&mut ws.stream, 0x2, &sealed);
    assert_eq!(close_code(&read_raw(&mut ws.stream)), 1008);
    server.stop();
}

/// Connect, retrying while the previous session still holds the slot.
fn connect_retrying(port: u16, token: &str) -> Ws {
    let deadline = Instant::now() + Duration::from_secs(5);
    loop {
        let mut stream = upgrade(port, "/ws?v=2");
        let (ns, nc, (op, proof)) = start_handshake(&mut stream, token);
        if op == 0x2 {
            let key = secure::token_bytes(token).unwrap();
            assert!(secure::mac_eq(&proof[4..], &secure::server_mac(&key, &ns, &nc)));
            return Ws {
                stream,
                session: secure::Session::client(&key, &ns, &nc),
            };
        }
        assert_eq!(close_code(&(op, proof)), secure::CLOSE_BUSY);
        assert!(Instant::now() < deadline, "slot never freed");
        thread::sleep(Duration::from_millis(50));
    }
}

#[test]
fn second_phone_is_refused_until_the_first_leaves() {
    let (mut server, port, token) = test_server();
    let first = Ws::connect(port, &token);

    let mut second = upgrade(port, "/ws?v=2");
    let (_, _, reply) = start_handshake(&mut second, &token);
    assert_eq!(close_code(&reply), secure::CLOSE_BUSY);

    // A device without the token cannot hold the slot: it fails the handshake.
    let mut stranger = upgrade(port, "/ws?v=2");
    let (_, _, reply) = start_handshake(&mut stranger, "00000000000000000000000000000000");
    assert_eq!(close_code(&reply), secure::CLOSE_BAD_TOKEN);

    first.close();
    connect_retrying(port, &token).close();
    server.stop();
}

/// One discovery request to the receiver's UDP port; the answer, if any.
fn discover(port: u16, nonce: [u8; 16]) -> Option<Vec<u8>> {
    let socket = UdpSocket::bind("127.0.0.1:0").unwrap();
    socket
        .set_read_timeout(Some(Duration::from_millis(500)))
        .unwrap();
    let mut request = discovery::REQUEST_MAGIC.to_vec();
    request.extend_from_slice(&nonce);
    request.resize(discovery::REQUEST_LEN, 0);
    let mut buf = [0u8; 128];
    for _ in 0..3 {
        socket.send_to(&request, ("127.0.0.1", port)).unwrap();
        if let Ok((len, _)) = socket.recv_from(&mut buf) {
            return Some(buf[..len].to_vec());
        }
    }
    None
}

#[test]
fn paired_phones_find_the_receiver_without_learning_the_token() {
    let (mut server, port, token) = test_server();
    let key = secure::token_bytes(&token).unwrap();
    let reply = discover(port, [0x5a; 16]).expect("discovery answer");
    assert_eq!(reply.len(), discovery::REPLY_LEN);
    assert_eq!(&reply[..4], discovery::REPLY_MAGIC);
    assert_eq!(&reply[4..20], &discovery::proof(&key, &[0x5a; 16]));
    assert_eq!(&reply[20..], &port.to_be_bytes());
    assert!(
        !reply.windows(16).any(|w| w == key),
        "the answer must not carry the token"
    );
    // A fresh nonce gives an unrelated proof.
    let other = discover(port, [0x5b; 16]).unwrap();
    assert_ne!(&other[4..20], &reply[4..20]);

    server.stop();
    assert!(discover(port, [0x5a; 16]).is_none(), "stop() ends discovery");
}

fn wait_for(path: &std::path::Path) -> bool {
    let deadline = Instant::now() + Duration::from_secs(5);
    while Instant::now() < deadline {
        if path.exists() {
            return true;
        }
        thread::sleep(Duration::from_millis(20));
    }
    false
}

#[test]
fn the_phone_starts_registered_actions_by_id_only() {
    use serde_json::json;
    let dir = std::env::temp_dir().join(format!("keydeck actions {}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    let (good, evil) = (dir.join("good"), dir.join("evil"));
    // Quotes and a space in the path: the command line reaches the shell as typed.
    let command = |path: &std::path::Path| format!("echo hi > \"{}\"", path.display());
    let set = |on: bool| {
        ActionSet::from_json(&json!({"on": on, "list": [
            {"id": "00000000000000aa", "name": "Good", "command": command(&good)}]}))
        .unwrap()
    };
    let actions = Arc::new(Actions::new(set(false)));
    let lines = Arc::new(Mutex::new(Vec::<String>::new()));
    let sink = lines.clone();
    let log: Logger = Arc::new(move |line: &str| sink.lock().unwrap().push(line.to_string()));
    let (mut server, port) = start_server_with(None, actions.clone(), log);
    let mut ws = Ws::connect(port, server.token());
    let run = r#"{"t":"x","i":"00000000000000aa"}"#;

    // Off: no names go out and nothing starts, even with a known ID.
    ws.send_json(r#"{"t":"al"}"#);
    assert_eq!(ws.read_json(), json!({"t": "al", "on": 0, "a": []}));
    ws.send_json(run);
    assert_eq!(ws.read_json(), json!({"t": "xr", "ok": 0, "e": "off"}));

    // Switched on in the window: the phone hears about it without asking.
    actions.set(set(true));
    assert_eq!(
        ws.read_json(),
        json!({"t": "al", "on": 1, "a": [{"i": "00000000000000aa", "n": "Good"}]})
    );

    // Commands, names and wrong types from the phone start nothing.
    let evil_command = command(&evil);
    for id in ["ffffffffffffffff", "Good", "", evil_command.as_str()] {
        ws.send_json(&json!({"t": "x", "i": id, "command": evil_command}).to_string());
        assert_eq!(ws.read_json(), json!({"t": "xr", "ok": 0, "e": "unknown"}), "{id}");
    }
    ws.send_json(&json!({"t": "x", "i": 0, "command": evil_command}).to_string());
    ws.send_json(&json!({"t": "x", "command": evil_command}).to_string());
    assert!(!good.exists());

    ws.send_json(run);
    assert_eq!(ws.read_json(), json!({"t": "xr", "ok": 1, "e": null}));
    ws.send_json(run);
    assert_eq!(ws.read_json(), json!({"t": "xr", "ok": 0, "e": "repeated"}));
    assert!(wait_for(&good), "the action ran");
    assert!(!evil.exists());

    // Removed from the list: the old ID is worth nothing.
    actions.set(ActionSet { on: true, list: Vec::new() });
    assert_eq!(ws.read_json(), json!({"t": "al", "on": 1, "a": []}));
    ws.send_json(run);
    assert_eq!(ws.read_json(), json!({"t": "xr", "ok": 0, "e": "unknown"}));

    server.stop();
    let lines = lines.lock().unwrap().join("\n");
    assert!(lines.contains("[action] started \"Good\""), "{lines}");
    assert!(lines.contains("refused: unknown ID \"ffffffffffffffff\""), "{lines}");
    assert!(lines.contains("refused: actions are turned off"), "{lines}");
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn web_pages_cannot_use_the_receiver() {
    let (mut server, port, token) = test_server();
    for path in ["/", "/pair", "/qr.png", "/status", "/ws"] {
        let headers = "Host: localhost\r\nOrigin: https://example.com\r\n";
        let response = http_get_with(port, path, headers);
        assert!(response.starts_with("HTTP/1.1 403"), "{path}: {response}");
        assert!(!response.contains(&token), "{path}");
    }
    server.stop();
}

#[test]
fn the_pairing_page_needs_a_loopback_name() {
    let (mut server, port, token) = test_server();
    for host in ["localhost", "LOCALHOST", "127.0.0.1", "[::1]"] {
        for host in [host.to_string(), format!("{host}:{port}")] {
            let response = http_get_with(port, "/pair", &format!("Host: {host}\r\n"));
            assert!(response.starts_with("HTTP/1.1 200"), "{host}: {response}");
            assert!(response.contains(&token), "{host}");
            assert!(!response.contains("Access-Control-Allow-Origin"), "{host}");
        }
    }
    for headers in ["", "Host: example.com\r\n", "Host: 127.0.0.1.example.com\r\n"] {
        for path in ["/", "/index.html", "/pair", "/qr.png"] {
            let response = http_get_with(port, path, headers);
            assert!(response.starts_with("HTTP/1.1 403"), "{headers}{path}: {response}");
            assert!(!response.contains(&token), "{headers}{path}");
        }
    }
    server.stop();
}

#[test]
fn a_slow_request_is_closed() {
    let (mut server, port) = start_server(None);
    let mut stream = TcpStream::connect(("127.0.0.1", port)).unwrap();
    stream
        .set_read_timeout(Some(Duration::from_millis(100)))
        .unwrap();
    // Keeps sending header bytes, never finishes the request.
    let started = Instant::now();
    let _ = stream.write_all(b"GET /status HTTP/1.1\r\nX: ");
    let closed = loop {
        let _ = stream.write_all(b"a");
        match stream.read(&mut [0u8; 16]) {
            Ok(0) => break true,
            Err(e) if !matches!(e.kind(), std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut) => break true,
            _ if started.elapsed() > Duration::from_secs(14) => break false,
            _ => {}
        }
    };
    assert!(closed, "still open after {:?}", started.elapsed());
    assert!(started.elapsed() > Duration::from_secs(8), "closed too early");
    server.stop();
}
