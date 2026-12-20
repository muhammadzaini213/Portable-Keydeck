#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use std::io::{BufRead, BufReader, Read, Write};
use std::net::TcpStream;
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::Mutex;
use std::thread;
use std::time::Duration;

use base64::Engine as _;
use tauri::{AppHandle, Emitter, Manager, State};

struct ServerState(Mutex<Option<Child>>);

/// How to run the KeyDeck server: a bundled binary or `python server.py`.
enum ServerLaunch {
    /// Standalone server built with PyInstaller, shipped next to the app binary.
    Bundled(PathBuf),
    /// `server.py` run with the system Python (development / source installs).
    Script(PathBuf),
}

impl ServerLaunch {
    fn path(&self) -> &PathBuf {
        match self {
            ServerLaunch::Bundled(path) | ServerLaunch::Script(path) => path,
        }
    }
}

/// Bundled server binary: Tauri places external binaries next to the app executable.
fn bundled_server() -> Option<PathBuf> {
    let exe = std::env::current_exe().ok()?;
    let dir = exe.parent()?;
    let name = if cfg!(windows) { "keydeck-server.exe" } else { "keydeck-server" };
    let path = dir.join(name);
    path.is_file().then_some(path)
}

/// Find server.py: env override, bundled resource, then project layout (dev).
fn server_script(app: &AppHandle) -> Option<PathBuf> {
    if let Ok(custom) = std::env::var("KEYDECK_SERVER") {
        let path = PathBuf::from(custom);
        if path.is_file() {
            return Some(path);
        }
    }
    if let Ok(dir) = app.path().resource_dir() {
        let path = dir.join("server.py");
        if path.is_file() {
            return Some(path);
        }
    }
    let dev = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("..")
        .join("..")
        .join("server.py");
    if dev.is_file() {
        return Some(dev);
    }
    None
}

/// KEYDECK_SERVER (a script) wins, then the bundled binary, then server.py with Python.
fn server_launch(app: &AppHandle) -> Option<ServerLaunch> {
    if std::env::var("KEYDECK_SERVER").is_err() {
        if let Some(bin) = bundled_server() {
            return Some(ServerLaunch::Bundled(bin));
        }
    }
    server_script(app).map(ServerLaunch::Script)
}

fn python_bin() -> String {
    if let Ok(custom) = std::env::var("KEYDECK_PYTHON") {
        if !custom.trim().is_empty() {
            return custom;
        }
    }
    if cfg!(windows) {
        "python".to_string()
    } else {
        "python3".to_string()
    }
}

#[tauri::command]
fn start_server(app: AppHandle, state: State<'_, ServerState>, port: u16) -> Result<String, String> {
    let mut guard = state.0.lock().map_err(|_| "state lock failed".to_string())?;
    if let Some(child) = guard.as_mut() {
        if matches!(child.try_wait(), Ok(None)) {
            return Ok("already running".into());
        }
        *guard = None;
    }
    let launch = server_launch(&app)
        .ok_or_else(|| "KeyDeck server not found (set KEYDECK_SERVER)".to_string())?;
    let workdir = launch
        .path()
        .parent()
        .map(|p| p.to_path_buf())
        .unwrap_or_else(|| PathBuf::from("."));
    let (program, mut cmd) = match &launch {
        ServerLaunch::Bundled(bin) => (bin.display().to_string(), Command::new(bin)),
        ServerLaunch::Script(script) => {
            let python = python_bin();
            let mut cmd = Command::new(&python);
            cmd.arg(script);
            (python, cmd)
        }
    };
    cmd.arg("--port")
        .arg(port.to_string())
        .arg("--no-qr")
        .arg("--exit-on-stdin-close")
        .current_dir(&workdir)
        // The server stops when this pipe closes: on Stop, on window close,
        // and also when the receiver crashes, because the OS closes it then.
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
    }
    let mut child = cmd
        .spawn()
        .map_err(|exc| format!("cannot start {program}: {exc}"))?;
    if let Some(stdout) = child.stdout.take() {
        let handle = app.clone();
        thread::spawn(move || {
            for line in BufReader::new(stdout).lines().map_while(Result::ok) {
                let _ = handle.emit("server-log", line);
            }
            let _ = handle.emit("server-state", false);
        });
    }
    if let Some(stderr) = child.stderr.take() {
        let handle = app.clone();
        thread::spawn(move || {
            for line in BufReader::new(stderr).lines().map_while(Result::ok) {
                let _ = handle.emit("server-log", line);
            }
        });
    }
    *guard = Some(child);
    let _ = app.emit("server-state", true);
    Ok("started".into())
}

/// Stop the server: close its stdin so it shuts down cleanly (releasing the
/// virtual input devices and audio routing), then kill it if it hangs.
/// Closing the pipe also reaches the real Python process behind the
/// PyInstaller one-file launcher, which a plain kill of the launcher would miss.
fn shutdown_child(child: &mut Child) {
    drop(child.stdin.take());
    for _ in 0..50 {
        match child.try_wait() {
            Ok(Some(_)) => return,
            Ok(None) => thread::sleep(Duration::from_millis(100)),
            Err(_) => break,
        }
    }
    let _ = child.kill();
    let _ = child.wait();
}

#[tauri::command]
fn stop_server(app: AppHandle, state: State<'_, ServerState>) -> Result<(), String> {
    let mut guard = state.0.lock().map_err(|_| "state lock failed".to_string())?;
    if let Some(mut child) = guard.take() {
        shutdown_child(&mut child);
    }
    let _ = app.emit("server-state", false);
    Ok(())
}

#[tauri::command]
fn server_running(state: State<'_, ServerState>) -> bool {
    if let Ok(mut guard) = state.0.lock() {
        if let Some(child) = guard.as_mut() {
            if matches!(child.try_wait(), Ok(None)) {
                return true;
            }
            *guard = None;
        }
    }
    false
}

fn http_get(port: u16, path: &str) -> Result<Vec<u8>, String> {
    let addr = format!("127.0.0.1:{port}");
    let mut stream = TcpStream::connect(&addr).map_err(|exc| exc.to_string())?;
    let _ = stream.set_read_timeout(Some(Duration::from_secs(3)));
    let request = format!(
        "GET {path} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nConnection: close\r\n\r\n"
    );
    stream
        .write_all(request.as_bytes())
        .map_err(|exc| exc.to_string())?;
    let mut response = Vec::new();
    stream
        .read_to_end(&mut response)
        .map_err(|exc| exc.to_string())?;
    let split = response
        .windows(4)
        .position(|window| window == b"\r\n\r\n")
        .ok_or_else(|| "bad HTTP response".to_string())?;
    Ok(response[split + 4..].to_vec())
}

#[tauri::command]
fn get_status(port: u16) -> Result<String, String> {
    let body = http_get(port, "/status")?;
    String::from_utf8(body).map_err(|exc| exc.to_string())
}

/// Pairing QR code as an SVG data URL, drawn here so the server needs no OpenCV.
#[tauri::command]
fn get_qr(port: u16) -> Result<String, String> {
    let body = http_get(port, "/status")?;
    let status: serde_json::Value =
        serde_json::from_slice(&body).map_err(|exc| format!("bad status: {exc}"))?;
    let url = status
        .get("pairing_url")
        .and_then(|value| value.as_str())
        .ok_or_else(|| "status has no pairing_url".to_string())?;
    let code = qrcode::QrCode::new(url.as_bytes()).map_err(|exc| exc.to_string())?;
    let svg = code
        .render::<qrcode::render::svg::Color>()
        .min_dimensions(256, 256)
        .quiet_zone(true)
        .build();
    Ok(format!(
        "data:image/svg+xml;base64,{}",
        base64::engine::general_purpose::STANDARD.encode(svg)
    ))
}

#[tauri::command]
fn server_location(app: AppHandle) -> String {
    server_launch(&app)
        .map(|launch| launch.path().display().to_string())
        .unwrap_or_else(|| "not found".into())
}

fn stop_child(app: &AppHandle) {
    if let Some(state) = app.try_state::<ServerState>() {
        if let Ok(mut guard) = state.0.lock() {
            if let Some(mut child) = guard.take() {
                shutdown_child(&mut child);
            }
        }
    }
}

fn main() {
    let app = tauri::Builder::default()
        .manage(ServerState(Mutex::new(None)))
        .invoke_handler(tauri::generate_handler![
            start_server,
            stop_server,
            server_running,
            get_status,
            get_qr,
            server_location
        ])
        .build(tauri::generate_context!())
        .expect("failed to build KeyDeck");

    app.run(|app_handle, event| {
        if let tauri::RunEvent::Exit = event {
            stop_child(app_handle);
        }
    });
}
