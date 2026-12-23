//! Headless KeyDeck server for development and tests. The desktop receiver
//! runs the same server in-process.

use std::io::{IsTerminal, Read};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

use keydeck_server::actions::{ActionSet, Actions};
use keydeck_server::{qr, Config, Logger, Server, DEFAULT_PORT};

const USAGE: &str = "usage: keydeck-server [--port PORT] [--bind ADDR] [--no-qr] [--dry-run]
                      [--event-log FILE] [--actions FILE] [--exit-on-stdin-close]

KeyDeck keyboard + touchpad server

options:
  --port PORT             port to listen on (default 8090)
  --bind ADDR             address to bind (default 0.0.0.0)
  --no-qr                 do not print the pairing QR code in the terminal
  --dry-run               do not create input devices (test the protocol only)
  --event-log FILE        write the uinput events to FILE instead of devices
  --actions FILE          JSON list of actions the phone may start
  --exit-on-stdin-close   stop when stdin closes";

static STOP: AtomicBool = AtomicBool::new(false);

#[cfg(unix)]
extern "C" fn on_signal(_: libc::c_int) {
    STOP.store(true, Ordering::SeqCst);
}

fn main() {
    let log: Logger = Arc::new(|line: &str| println!("{line}"));
    let mut config = Config::new(DEFAULT_PORT, log);
    let mut no_qr = false;
    let mut exit_on_stdin_close = false;
    let mut args = std::env::args().skip(1);
    while let Some(arg) = args.next() {
        let mut value = |name: &str| {
            args.next().unwrap_or_else(|| {
                eprintln!("{USAGE}\nkeydeck-server: error: argument {name}: expected one argument");
                std::process::exit(2)
            })
        };
        match arg.as_str() {
            "-h" | "--help" => {
                println!("{USAGE}");
                return;
            }
            "--port" => {
                config.port = value("--port").parse().unwrap_or_else(|_| {
                    eprintln!("keydeck-server: error: argument --port: invalid int value");
                    std::process::exit(2)
                })
            }
            "--bind" => config.bind = value("--bind"),
            "--event-log" => config.event_log = Some(PathBuf::from(value("--event-log"))),
            "--actions" => {
                let path = value("--actions");
                let set = std::fs::read_to_string(&path)
                    .map_err(|e| e.to_string())
                    .and_then(|text| serde_json::from_str(&text).map_err(|e| e.to_string()))
                    .and_then(|json| ActionSet::from_json(&json))
                    .unwrap_or_else(|error| {
                        eprintln!("keydeck-server: error: {path}: {error}");
                        std::process::exit(2)
                    });
                config.actions = Arc::new(Actions::new(set));
            }
            "--no-qr" => no_qr = true,
            "--dry-run" => config.dry_run = true,
            "--exit-on-stdin-close" => exit_on_stdin_close = true,
            other => {
                eprintln!("{USAGE}\nkeydeck-server: error: unrecognized arguments: {other}");
                std::process::exit(2);
            }
        }
    }

    #[cfg(unix)]
    unsafe {
        libc::signal(libc::SIGINT, on_signal as *const () as libc::sighandler_t);
        libc::signal(libc::SIGTERM, on_signal as *const () as libc::sighandler_t);
    }

    let mut server = match Server::start(config) {
        Ok(server) => server,
        Err(error) => {
            eprintln!("{error}");
            std::process::exit(1);
        }
    };
    println!(" Press Ctrl+C to stop.");

    if !no_qr && std::io::stdout().is_terminal() {
        if let Some(code) = qr::terminal(&server.pairing_url()) {
            println!("\nScan this QR code with the KeyDeck Android app:\n");
            println!("{code}\n");
        }
    }

    if exit_on_stdin_close {
        thread::spawn(|| {
            let mut buf = [0u8; 4096];
            let mut stdin = std::io::stdin();
            while matches!(stdin.read(&mut buf), Ok(n) if n > 0) {}
            println!("[deck] receiver closed the control pipe; stopping.");
            STOP.store(true, Ordering::SeqCst);
        });
    }

    while !STOP.load(Ordering::SeqCst) {
        thread::sleep(Duration::from_millis(100));
    }
    server.stop();
}
