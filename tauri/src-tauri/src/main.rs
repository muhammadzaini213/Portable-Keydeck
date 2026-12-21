#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use std::sync::{Arc, Mutex};

use base64::Engine as _;
use keydeck_server::{Config, Logger, Server};
use tauri::{AppHandle, Emitter, Manager, State};

/// The KeyDeck server runs inside the receiver process.
struct ServerState(Mutex<Option<Server>>);

#[tauri::command]
async fn start_server(
    app: AppHandle,
    state: State<'_, ServerState>,
    port: u16,
) -> Result<String, String> {
    let mut guard = state
        .0
        .lock()
        .map_err(|_| "state lock failed".to_string())?;
    if guard.is_some() {
        return Ok("already running".into());
    }
    let handle = app.clone();
    let log: Logger = Arc::new(move |line: &str| {
        let _ = handle.emit("server-log", line.to_string());
    });
    let server = Server::start(Config::new(port, log))?;
    *guard = Some(server);
    let _ = app.emit("server-state", true);
    Ok("started".into())
}

/// Stop the server: closes every phone connection, stops the streams,
/// restores audio routing and the display mode, removes the virtual devices.
fn stop(app: &AppHandle) {
    if let Some(state) = app.try_state::<ServerState>() {
        let server = state.0.lock().ok().and_then(|mut guard| guard.take());
        if let Some(mut server) = server {
            server.stop();
        }
    }
}

#[tauri::command]
async fn stop_server(app: AppHandle) -> Result<(), String> {
    stop(&app);
    let _ = app.emit("server-state", false);
    Ok(())
}

#[tauri::command]
fn server_running(state: State<'_, ServerState>) -> bool {
    state.0.lock().map(|guard| guard.is_some()).unwrap_or(false)
}

fn with_server<T>(
    state: &State<'_, ServerState>,
    f: impl FnOnce(&Server) -> T,
) -> Result<T, String> {
    let guard = state
        .0
        .lock()
        .map_err(|_| "state lock failed".to_string())?;
    guard
        .as_ref()
        .map(f)
        .ok_or_else(|| "server not running".to_string())
}

#[tauri::command]
fn get_status(state: State<'_, ServerState>, port: u16) -> Result<String, String> {
    let _ = port;
    with_server(&state, Server::receiver_status_json)
}

/// Pairing QR code as an SVG data URL.
#[tauri::command]
fn get_qr(state: State<'_, ServerState>, port: u16) -> Result<String, String> {
    let _ = port;
    let url = with_server(&state, Server::pairing_url)?;
    let svg = keydeck_server::qr::svg(&url).ok_or_else(|| "cannot draw the QR code".to_string())?;
    Ok(format!(
        "data:image/svg+xml;base64,{}",
        base64::engine::general_purpose::STANDARD.encode(svg)
    ))
}

#[tauri::command]
fn server_location() -> String {
    "built-in server".into()
}

/// SIGINT/SIGTERM (Ctrl+C, logout, kill) exit through Tauri, so the server
/// still restores audio routing and the display mode on the way out.
#[cfg(unix)]
fn exit_on_signals(app: AppHandle) {
    use std::io::Read;
    use std::os::unix::io::FromRawFd;
    use std::sync::atomic::{AtomicI32, Ordering};

    static PIPE_WRITE: AtomicI32 = AtomicI32::new(-1);
    extern "C" fn on_signal(_: libc::c_int) {
        let fd = PIPE_WRITE.load(Ordering::Relaxed);
        if fd >= 0 {
            unsafe { libc::write(fd, b"x".as_ptr() as *const libc::c_void, 1) };
        }
    }
    let mut fds = [0; 2];
    if unsafe { libc::pipe(fds.as_mut_ptr()) } != 0 {
        return;
    }
    PIPE_WRITE.store(fds[1], Ordering::Relaxed);
    unsafe {
        libc::signal(libc::SIGINT, on_signal as *const () as libc::sighandler_t);
        libc::signal(libc::SIGTERM, on_signal as *const () as libc::sighandler_t);
    }
    let mut reader = unsafe { std::fs::File::from_raw_fd(fds[0]) };
    std::thread::spawn(move || {
        let mut byte = [0u8; 1];
        if reader.read(&mut byte).is_ok() {
            app.exit(0);
        }
    });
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
    #[cfg(unix)]
    exit_on_signals(app.handle().clone());

    app.run(|app_handle, event| {
        if let tauri::RunEvent::Exit = event {
            stop(app_handle);
        }
    });
}
