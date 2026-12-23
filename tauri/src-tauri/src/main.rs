#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use std::path::PathBuf;
use std::sync::{Arc, Mutex};

use base64::Engine as _;
use keydeck_server::actions::{ActionSet, Actions};
use keydeck_server::{Config, Logger, Server};
use tauri::menu::{Menu, MenuItem, PredefinedMenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Emitter, Manager, State, WindowEvent, Wry};
use tauri_plugin_autostart::{MacosLauncher, ManagerExt};

/// Started by the login autostart entry: no window, server on.
const HIDDEN_ARG: &str = "--hidden";
const DEFAULT_PORT: u16 = 8090;

/// The KeyDeck server runs inside the receiver process.
struct ServerState(Mutex<Option<Server>>);

/// Tray menu entries whose text changes (language, server state).
struct TrayMenu {
    show: MenuItem<Wry>,
    toggle: MenuItem<Wry>,
    quit: MenuItem<Wry>,
    lang: Mutex<String>,
}

// ---------------------------------------------------------------------------
// Settings (port, pairing token, actions), kept in the app config folder
// ---------------------------------------------------------------------------

fn settings_path(app: &AppHandle) -> Option<PathBuf> {
    app.path()
        .app_config_dir()
        .ok()
        .map(|dir| dir.join("settings.json"))
}

fn load_settings(app: &AppHandle) -> serde_json::Value {
    settings_path(app)
        .and_then(|path| std::fs::read_to_string(path).ok())
        .and_then(|text| serde_json::from_str(&text).ok())
        .filter(|value: &serde_json::Value| value.is_object())
        .unwrap_or_else(|| serde_json::json!({}))
}

fn save_setting(app: &AppHandle, key: &str, value: serde_json::Value) {
    // One read-change-write at a time, so no setting is lost.
    static SAVING: Mutex<()> = Mutex::new(());
    let _saving = SAVING.lock().unwrap_or_else(|p| p.into_inner());
    let Some(path) = settings_path(app) else {
        return;
    };
    let mut settings = load_settings(app);
    settings[key] = value;
    if let Some(dir) = path.parent() {
        let _ = std::fs::create_dir_all(dir);
    }
    write_private(&path, settings.to_string().as_bytes());
}

/// The settings hold the pairing token, so only the user may read them.
fn write_private(path: &std::path::Path, data: &[u8]) {
    #[cfg(unix)]
    {
        use std::io::Write as _;
        use std::os::unix::fs::{OpenOptionsExt as _, PermissionsExt as _};
        let file = std::fs::OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(true)
            .mode(0o600)
            .open(path);
        if let Ok(mut file) = file {
            let _ = file.set_permissions(std::fs::Permissions::from_mode(0o600));
            let _ = file.write_all(data);
        }
    }
    #[cfg(not(unix))]
    {
        let _ = std::fs::write(path, data);
    }
}

/// The pairing token stays the same between runs, so a paired phone can
/// reconnect (and find the receiver again by discovery) without a new scan.
fn saved_token(app: &AppHandle) -> Result<String, String> {
    let current = load_settings(app)["token"].as_str().map(str::to_string);
    if let Some(token) = current.filter(|t| keydeck_server::secure::token_bytes(t).is_some()) {
        return Ok(token);
    }
    let token = keydeck_server::generate_token()?;
    save_setting(app, "token", token.clone().into());
    Ok(token)
}

fn saved_port(app: &AppHandle) -> u16 {
    load_settings(app)["port"]
        .as_u64()
        .and_then(|port| u16::try_from(port).ok())
        .filter(|port| *port > 0)
        .unwrap_or(DEFAULT_PORT)
}

// ---------------------------------------------------------------------------
// Server
// ---------------------------------------------------------------------------

fn is_running(app: &AppHandle) -> bool {
    app.try_state::<ServerState>()
        .and_then(|state| state.0.lock().ok().map(|guard| guard.is_some()))
        .unwrap_or(false)
}

fn start(app: &AppHandle, port: u16) -> Result<String, String> {
    let state = app.state::<ServerState>();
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
    let mut config = Config::new(port, log);
    config.token = Some(saved_token(app)?);
    config.actions = app.state::<Arc<Actions>>().inner().clone();
    let server = Server::start(config)?;
    *guard = Some(server);
    drop(guard);
    save_setting(app, "port", port.into());
    let _ = app.emit("server-state", true);
    update_tray(app);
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

fn stop_and_notify(app: &AppHandle) {
    stop(app);
    let _ = app.emit("server-state", false);
    update_tray(app);
}

#[tauri::command]
async fn start_server(app: AppHandle, port: u16) -> Result<String, String> {
    start(&app, port)
}

#[tauri::command]
async fn stop_server(app: AppHandle) -> Result<(), String> {
    stop_and_notify(&app);
    Ok(())
}

/// Replace the pairing token: every paired phone has to scan the new QR code.
/// A running receiver restarts with the new token.
#[tauri::command]
async fn new_pairing_code(app: AppHandle) -> Result<(), String> {
    let token = keydeck_server::generate_token()?;
    save_setting(&app, "token", token.into());
    let running_port = app
        .state::<ServerState>()
        .0
        .lock()
        .ok()
        .and_then(|guard| guard.as_ref().map(Server::port));
    if let Some(port) = running_port {
        stop(&app);
        start(&app, port)?;
    }
    let _ = app.emit(
        "server-log",
        "[pairing] new pairing code: scan the QR code again on every phone".to_string(),
    );
    Ok(())
}

#[tauri::command]
fn server_running(app: AppHandle) -> bool {
    is_running(&app)
}

/// Port the receiver used last (the window's port field starts with it).
#[tauri::command]
fn get_port(app: AppHandle) -> u16 {
    saved_port(&app)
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

// ---------------------------------------------------------------------------
// Actions the phone may start
// ---------------------------------------------------------------------------

#[tauri::command]
fn get_actions(actions: State<'_, Arc<Actions>>) -> serde_json::Value {
    actions.get().to_json()
}

/// Check, save and apply the list; returns it with the IDs of new entries.
#[tauri::command]
async fn set_actions(
    app: AppHandle,
    actions: serde_json::Value,
) -> Result<serde_json::Value, String> {
    let set = ActionSet::from_json(&actions)?;
    let saved = set.to_json();
    save_setting(&app, "actions", saved.clone());
    let live = app.state::<Arc<Actions>>().inner().clone();
    live.set(set);
    Ok(saved)
}

/// The window's Try button.
#[tauri::command]
async fn try_action(app: AppHandle, id: String) {
    let handle = app.clone();
    let log: Logger = Arc::new(move |line: &str| {
        let _ = handle.emit("server-log", line.to_string());
    });
    let live = app.state::<Arc<Actions>>().inner().clone();
    // A refusal is in the log already.
    let _ = live.run(&id, &log);
}

// ---------------------------------------------------------------------------
// Start with the computer
// ---------------------------------------------------------------------------

#[tauri::command]
fn get_autostart(app: AppHandle) -> bool {
    app.autolaunch().is_enabled().unwrap_or(false)
}

#[tauri::command]
fn set_autostart(app: AppHandle, enabled: bool) -> Result<bool, String> {
    let manager = app.autolaunch();
    let result = if enabled {
        manager.enable()
    } else {
        manager.disable()
    };
    result.map_err(|e| e.to_string())?;
    Ok(manager.is_enabled().unwrap_or(enabled))
}

// ---------------------------------------------------------------------------
// Window and tray
// ---------------------------------------------------------------------------

fn show_window(app: &AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        let _ = window.unminimize();
        let _ = window.show();
        let _ = window.set_focus();
    }
}

fn tray_text(lang: &str, key: &str) -> &'static str {
    let id = lang == "id";
    match key {
        "show" if id => "Tampilkan KeyDeck",
        "show" => "Show KeyDeck",
        "start" if id => "Mulai penerima",
        "start" => "Start receiver",
        "stop" if id => "Hentikan penerima",
        "stop" => "Stop receiver",
        "quit" if id => "Keluar",
        _ => "Quit",
    }
}

fn update_tray(app: &AppHandle) {
    let Some(menu) = app.try_state::<TrayMenu>() else {
        return;
    };
    let lang = menu.lang.lock().map(|l| l.clone()).unwrap_or_default();
    let running = is_running(app);
    let _ = menu.show.set_text(tray_text(&lang, "show"));
    let _ = menu
        .toggle
        .set_text(tray_text(&lang, if running { "stop" } else { "start" }));
    let _ = menu.quit.set_text(tray_text(&lang, "quit"));
    if let Some(tray) = app.tray_by_id("main") {
        let tip = if running {
            "KeyDeck · receiver running"
        } else {
            "KeyDeck"
        };
        let _ = tray.set_tooltip(Some(tip));
    }
}

/// The window's EN | ID switch also names the tray entries.
#[tauri::command]
fn set_tray_language(app: AppHandle, lang: String) {
    if let Some(menu) = app.try_state::<TrayMenu>() {
        if let Ok(mut current) = menu.lang.lock() {
            *current = lang;
        }
    }
    update_tray(&app);
}

fn build_tray(app: &AppHandle) -> tauri::Result<()> {
    let show = MenuItem::with_id(app, "show", tray_text("en", "show"), true, None::<&str>)?;
    let toggle = MenuItem::with_id(app, "toggle", tray_text("en", "start"), true, None::<&str>)?;
    let quit = MenuItem::with_id(app, "quit", tray_text("en", "quit"), true, None::<&str>)?;
    let separator = PredefinedMenuItem::separator(app)?;
    let menu = Menu::with_items(app, &[&show, &toggle, &separator, &quit])?;

    let mut builder = TrayIconBuilder::with_id("main")
        .tooltip("KeyDeck")
        .menu(&menu)
        .show_menu_on_left_click(false)
        .on_menu_event(|app, event| match event.id.as_ref() {
            "show" => show_window(app),
            "toggle" => {
                if is_running(app) {
                    stop_and_notify(app);
                } else if let Err(e) = start(app, saved_port(app)) {
                    let _ = app.emit("server-log", format!("[error] {e}"));
                    show_window(app);
                }
            }
            "quit" => app.exit(0),
            _ => {}
        })
        .on_tray_icon_event(|tray, event| {
            if let TrayIconEvent::Click {
                button: MouseButton::Left,
                button_state: MouseButtonState::Up,
                ..
            } = event
            {
                show_window(tray.app_handle());
            }
        });
    if let Some(icon) = app.default_window_icon() {
        builder = builder.icon(icon.clone());
    }
    builder.build(app)?;
    app.manage(TrayMenu {
        show,
        toggle,
        quit,
        lang: Mutex::new("en".into()),
    });
    Ok(())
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
    let hidden = std::env::args().any(|arg| arg == HIDDEN_ARG);
    let app = tauri::Builder::default()
        .plugin(tauri_plugin_autostart::init(
            MacosLauncher::LaunchAgent,
            Some(vec![HIDDEN_ARG]),
        ))
        .manage(ServerState(Mutex::new(None)))
        .invoke_handler(tauri::generate_handler![
            start_server,
            stop_server,
            server_running,
            new_pairing_code,
            get_port,
            get_status,
            get_qr,
            server_location,
            get_actions,
            set_actions,
            try_action,
            get_autostart,
            set_autostart,
            set_tray_language
        ])
        .setup(move |app| {
            let handle = app.handle().clone();
            let saved = ActionSet::from_saved(&load_settings(&handle)["actions"]);
            app.manage(Arc::new(Actions::new(saved)));
            // Without a tray (no indicator support) the window is the only way
            // back in, so it stays visible and closing it quits.
            let tray = build_tray(&handle);
            if let Err(e) = &tray {
                eprintln!("keydeck: no tray icon: {e}");
            }
            if hidden && tray.is_ok() {
                if let Err(e) = start(&handle, saved_port(&handle)) {
                    eprintln!("keydeck: cannot start the receiver: {e}");
                    show_window(&handle);
                }
            } else {
                show_window(&handle);
            }
            Ok(())
        })
        .on_window_event(|window, event| {
            // While the receiver runs, closing the window keeps it in the tray.
            if let WindowEvent::CloseRequested { api, .. } = event {
                let app = window.app_handle();
                if is_running(app) && app.tray_by_id("main").is_some() {
                    api.prevent_close();
                    let _ = window.hide();
                    let _ = app.emit(
                        "server-log",
                        "[receiver] window closed; KeyDeck keeps running in the tray".to_string(),
                    );
                }
            }
        })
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
