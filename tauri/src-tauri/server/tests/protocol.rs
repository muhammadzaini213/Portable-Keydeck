//! Replays tests/protocol/messages.jsonl against the in-process server and
//! compares the input events with tests/protocol/expected-events.txt, which
//! was recorded from the original Python server (tests/protocol/parity.py).
//! Also checks /status and that stop() frees the port.

use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use keydeck_server::{Config, Logger, Server};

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

fn http_get(port: u16, path: &str) -> String {
    let mut stream = TcpStream::connect(("127.0.0.1", port)).unwrap();
    stream
        .set_read_timeout(Some(Duration::from_secs(5)))
        .unwrap();
    write!(
        stream,
        "GET {path} HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
    )
    .unwrap();
    let mut response = Vec::new();
    stream.read_to_end(&mut response).unwrap();
    String::from_utf8_lossy(&response).into_owned()
}

struct Ws(TcpStream);

impl Ws {
    fn connect(port: u16, token: &str) -> Ws {
        let mut stream = TcpStream::connect(("127.0.0.1", port)).unwrap();
        stream
            .set_read_timeout(Some(Duration::from_secs(5)))
            .unwrap();
        write!(
            stream,
            "GET /ws?t={token} HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\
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
        Ws(stream)
    }

    fn send(&mut self, opcode: u8, payload: &[u8]) {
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
        self.0.write_all(&frame).unwrap();
    }

    fn read_frame(&mut self) -> (u8, Vec<u8>) {
        let mut head = [0u8; 2];
        self.0.read_exact(&mut head).unwrap();
        let mut len = (head[1] & 0x7F) as usize;
        if len == 126 {
            let mut ext = [0u8; 2];
            self.0.read_exact(&mut ext).unwrap();
            len = u16::from_be_bytes(ext) as usize;
        }
        let mut payload = vec![0u8; len];
        self.0.read_exact(&mut payload).unwrap();
        (head[0] & 0x0F, payload)
    }

    fn close(mut self) {
        self.send(0x8, b"");
        // Skip keep-alive pings the server may have sent meanwhile.
        let opcode = loop {
            let (opcode, _) = self.read_frame();
            if opcode != 0x9 {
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

    let port = free_port();
    let quiet: Logger = Arc::new(|_| {});
    let mut config = Config::new(port, quiet);
    config.bind = "127.0.0.1".into();
    config.dry_run = true;
    config.event_log = Some(log_path.clone());
    let mut server = Server::start(config).expect("server starts");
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
        ws.send(0x1, line.as_bytes());
    }
    ws.send(0x9, b"hi");
    let (opcode, payload) = ws.read_frame();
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
    let port = free_port();
    let quiet: Logger = Arc::new(|_| {});
    let mut config = Config::new(port, quiet);
    config.bind = "127.0.0.1".into();
    config.dry_run = true;
    let mut server = Server::start(config).expect("server starts");
    let token = server.token().to_string();
    let mut ws = Ws::connect(port, &token);
    ws.send(0x1, br#"{"t":"k","c":30,"d":1}"#);
    let started = Instant::now();
    server.stop();
    assert!(
        started.elapsed() < Duration::from_secs(5),
        "stop took {:?}",
        started.elapsed()
    );
    let mut buf = [0u8; 16];
    assert!(
        matches!(ws.0.read(&mut buf), Ok(0) | Err(_)),
        "connection still open after stop"
    );
}

fn ws_rejection(port: u16, target: &str) -> String {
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
fn websocket_rejects_missing_or_wrong_pairing_token() {
    let port = free_port();
    let quiet: Logger = Arc::new(|_| {});
    let mut config = Config::new(port, quiet);
    config.bind = "127.0.0.1".into();
    config.dry_run = true;
    let mut server = Server::start(config).expect("server starts");
    let token = server.token().to_string();

    for target in ["/ws", "/ws?t=", "/ws?t=wrong", "/ws?t=00000000000000000000000000000000"] {
        let response = ws_rejection(port, target);
        assert!(response.starts_with("HTTP/1.1 401"), "{target}: {response}");
        assert!(!response.contains("101 Switching Protocols"), "{response}");
    }

    let ws = Ws::connect(port, &token);
    ws.close();
    server.stop();
}

#[test]
fn second_phone_is_refused_until_the_first_leaves() {
    let port = free_port();
    let quiet: Logger = Arc::new(|_| {});
    let mut config = Config::new(port, quiet);
    config.bind = "127.0.0.1".into();
    config.dry_run = true;
    let mut server = Server::start(config).expect("server starts");
    let token = server.token().to_string();

    let first = Ws::connect(port, &token);
    let response = ws_rejection(port, &format!("/ws?t={token}"));
    assert!(response.starts_with("HTTP/1.1 409"), "{response}");
    assert!(!response.contains("101 Switching Protocols"), "{response}");

    first.close();
    // The slot frees as soon as the first connection's thread ends.
    let deadline = Instant::now() + Duration::from_secs(5);
    loop {
        let response = ws_rejection_or_open(port, &token);
        if response.starts_with("HTTP/1.1 101") {
            break;
        }
        assert!(Instant::now() < deadline, "slot not freed: {response}");
        thread::sleep(Duration::from_millis(50));
    }
    server.stop();
}

/// Like `ws_rejection`, but returns as soon as the response head is read.
fn ws_rejection_or_open(port: u16, token: &str) -> String {
    let mut stream = TcpStream::connect(("127.0.0.1", port)).unwrap();
    stream
        .set_read_timeout(Some(Duration::from_secs(5)))
        .unwrap();
    write!(
        stream,
        "GET /ws?t={token} HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\
         Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n"
    )
    .unwrap();
    let mut head = Vec::new();
    let mut byte = [0u8; 1];
    while !head.ends_with(b"\r\n\r\n") {
        if stream.read_exact(&mut byte).is_err() {
            break;
        }
        head.push(byte[0]);
    }
    String::from_utf8_lossy(&head).into_owned()
}
