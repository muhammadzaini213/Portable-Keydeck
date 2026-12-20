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
    let script = server_script(&app)
        .ok_or_else(|| "server.py not found (set KEYDECK_SERVER)".to_string())?;
    let workdir = script
        .parent()
        .map(|p| p.to_path_buf())
        .unwrap_or_else(|| PathBuf::from("."));
    let mut cmd = Command::new(python_bin());
    cmd.arg(&script)
        .arg("--port")
        .arg(port.to_string())
        .arg("--no-qr")
        .current_dir(&workdir)
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
    }
    let mut child = cmd
        .spawn()
        .map_err(|exc| format!("cannot start {}: {exc}", python_bin()))?;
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

#[tauri::command]
fn stop_server(app: AppHandle, state: State<'_, ServerState>) -> Result<(), String> {
    let mut guard = state.0.lock().map_err(|_| "state lock failed".to_string())?;
    if let Some(mut child) = guard.take() {
        let _ = child.kill();
        let _ = child.wait();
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

#[tauri::command]
fn get_qr(port: u16) -> Result<String, String> {
    let body = http_get(port, "/qr.png")?;
    Ok(format!(
        "data:image/png;base64,{}",
        base64::engine::general_purpose::STANDARD.encode(body)
    ))
}

#[tauri::command]
fn server_location(app: AppHandle) -> String {
    server_script(&app)
        .map(|path| path.display().to_string())
        .unwrap_or_else(|| "not found".into())
}

fn stop_child(app: &AppHandle) {
    if let Some(state) = app.try_state::<ServerState>() {
        if let Ok(mut guard) = state.0.lock() {
            if let Some(mut child) = guard.take() {
                let _ = child.kill();
                let _ = child.wait();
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
