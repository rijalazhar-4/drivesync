pub mod config;
mod clipboard;
pub mod discovery;
pub mod protocol;
pub mod vfs;

use crate::config::{AppConfig, TrustedPeer};
use crate::discovery::{pair_with_device, DiscoveredDevice, DiscoveryService};
use crate::protocol::client::DriveSyncClient;
use crate::protocol::models::HelloRequest;
use crate::protocol::tls::DeviceIdentity;
use crate::vfs::manager::{
    is_winfsp_installed, list_available_drive_letters, pick_default_drive_letter, DriveMountManager,
};
use serde::Serialize;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, RwLock};
use std::time::Duration;
use tauri::menu::{Menu, MenuItem, PredefinedMenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Emitter, Manager, State, WindowEvent};
use tauri_plugin_autostart::ManagerExt;

const TRAY_ID: &str = "main-tray";

#[derive(Debug, Clone, Serialize)]
pub struct AppStatusSnapshot {
    pub winfsp_installed: bool,
    pub mounted: bool,
    pub drive_letter: Option<String>,
    pub connected_peer_uuid: Option<String>,
    pub connected_peer_name: Option<String>,
    pub connected_ip: Option<String>,
    pub battery_pct: Option<i32>,
    pub is_charging: Option<bool>,
    pub storage_total: Option<u64>,
    pub storage_available: Option<u64>,
    pub read_bytes_per_sec: u64,
    pub write_bytes_per_sec: u64,
    pub effective_readonly: bool,
    pub error: Option<String>,
}

pub struct AppState {
    pub data_dir: PathBuf,
    pub config: RwLock<AppConfig>,
    pub identity: DeviceIdentity,
    pub discovery: DiscoveryService,
    pub mount_manager: Arc<DriveMountManager>,
    pub status: Arc<RwLock<AppStatusSnapshot>>,
    pub manual_unmount: Arc<AtomicBool>,
    mount_lock: tokio::sync::Mutex<()>,
    clipboard_paused_until: AtomicU64,
    clipboard_status: RwLock<clipboard::ClipboardStatus>,
}

fn build_tray_menu(app: &AppHandle, st: &AppStatusSnapshot, lang: &str) -> tauri::Result<Menu<tauri::Wry>> {
    let auto_id = lang == "auto" && unsafe {
        windows_sys::Win32::Globalization::GetUserDefaultUILanguage() & 0x3ff == 0x21
    };
    let dict: serde_json::Value = serde_json::from_str(if lang == "id" || auto_id {
        include_str!("../../src/i18n/id.json")
    } else {
        include_str!("../../src/i18n/en.json")
    }).expect("validated translation resources");
    let text = |key: &str| dict[key].as_str().unwrap_or_default();
    let mut header_text = format!("DriveSync — {}", text("status.disconnected"));
    if let (true, Some(letter)) = (st.mounted, &st.drive_letter) {
        header_text = format!("DriveSync — {} ({letter}\\)", text("status.connected"));
        if st.read_bytes_per_sec > 0 || st.write_bytes_per_sec > 0 {
            header_text.push_str(&format!(" · {}", text("tray.active")));
        }
    }

    let header = MenuItem::with_id(app, "header", header_text, false, None::<&str>)?;
    let open_exp = MenuItem::with_id(
        app,
        "open_explorer",
        text("drive.openExplorer"),
        st.mounted,
        None::<&str>,
    )?;
    let toggle_mount = MenuItem::with_id(
        app,
        "toggle_mount",
        text(if st.mounted { "drive.unmount" } else { "drive.mount" }),
        st.winfsp_installed,
        None::<&str>,
    )?;
    let open_app = MenuItem::with_id(
        app,
        "open_app",
        text("tray.open"),
        true,
        None::<&str>,
    )?;
    let sep = PredefinedMenuItem::separator(app)?;
    let quit = MenuItem::with_id(
        app,
        "quit",
        text("tray.quit"),
        true,
        None::<&str>,
    )?;

    Menu::with_items(app, &[&header, &open_exp, &toggle_mount, &open_app, &sep, &quit])
}

fn update_tray(app: &AppHandle) {
    let state = app.state::<AppState>();
    let st = state.status.read().unwrap().clone();
    let lang = state.config.read().unwrap().language.clone();
    if let Some(tray) = app.tray_by_id(TRAY_ID) {
        if let Ok(menu) = build_tray_menu(app, &st, &lang) {
            let _ = tray.set_menu(Some(menu));
        }
    }
}

async fn perform_mount(
    app: &AppHandle,
    peer_uuid: String,
    ip_override: Option<String>,
    port_override: Option<u16>,
    drive_letter: Option<String>,
) -> Result<AppStatusSnapshot, String> {
    let state = app.state::<AppState>();
    let _mount_guard = state.mount_lock.lock().await;
    if state.status.read().unwrap().mounted {
        return Ok(state.status.read().unwrap().clone());
    }
    if !is_winfsp_installed() {
        return Err("WinFsp is not installed".to_string());
    }
    state.manual_unmount.store(false, Ordering::Release);

    let (peer, win_uuid, win_name, client_ro, pref_drive) = {
        let cfg = state.config.read().unwrap();
        let peer = cfg
            .find_peer_by_uuid(&peer_uuid)
            .cloned()
            .ok_or_else(|| "Peer not found in trusted list".to_string())?;
        (
            peer,
            cfg.device_uuid.clone(),
            cfg.device_name.clone(),
            cfg.read_only,
            cfg.default_drive_letter.clone(),
        )
    };

    let ip = ip_override.unwrap_or_else(|| peer.last_ip.clone());
    let port = port_override.unwrap_or(peer.last_port);
    let letter = pick_default_drive_letter(drive_letter.as_deref().or(pref_drive.as_deref()))
        .ok_or_else(|| "No available drive letters (D:-Z:)".to_string())?;

    let client = DriveSyncClient::connect(&ip, port, &state.identity, &peer.cert_sha256).await?;
    let hello = client
        .hello(&HelloRequest {
            protocol_version: 1,
            device_uuid: win_uuid,
            device_name: win_name,
            app_version: env!("CARGO_PKG_VERSION").to_string(),
            client_readonly: client_ro,
        })
        .await
        .map_err(|e| format!("HELLO failed: {e}"))?;

    if hello.protocol_version != 1 || hello.device_uuid != peer.uuid {
        return Err("Unexpected Android device or protocol version".into());
    }
    if state.manual_unmount.load(Ordering::Acquire)
        || state.config.read().unwrap().find_peer_by_uuid(&peer_uuid).map(|p| &p.cert_sha256) != Some(&peer.cert_sha256)
    {
        return Err("Mount cancelled".into());
    }
    let effective_ro = client_ro || hello.readonly
        || !hello.capabilities.iter().any(|c| c == "staged_close_v1");
    let rt = tokio::runtime::Handle::current();
    state.mount_manager.mount(
        client.clone(),
        rt,
        peer.cert_sha256.clone(),
        hello.device_name.clone(),
        letter.clone(),
        effective_ro,
    )?;

    {
        let mut cfg = state.config.write().unwrap();
        if let Some(p) = cfg.trusted_peers.iter_mut().find(|p| p.uuid == peer.uuid) {
            p.last_ip = ip.clone();
            p.last_port = port;
        }
        let _ = cfg.save(&state.data_dir);
    }

    let snap = AppStatusSnapshot {
        winfsp_installed: true,
        mounted: true,
        drive_letter: Some(letter),
        connected_peer_uuid: Some(peer.uuid.clone()),
        connected_peer_name: Some(hello.device_name.clone()),
        connected_ip: Some(format!("{ip}:{port}")),
        battery_pct: Some(hello.battery_pct),
        is_charging: Some(hello.is_charging),
        storage_total: Some(hello.storage_total),
        storage_available: Some(hello.storage_available),
        read_bytes_per_sec: 0,
        write_bytes_per_sec: 0,
        effective_readonly: effective_ro,
        error: None,
    };
    *state.status.write().unwrap() = snap.clone();
    let _ = app.emit("status-changed", &snap);
    update_tray(app);

    let clipboard_supported = hello.capabilities.iter().any(|capability| capability == "clipboard_v1");
    *state.clipboard_status.write().unwrap() = clipboard::ClipboardStatus {
        supported: clipboard_supported,
        ..Default::default()
    };
    if clipboard_supported {
        tokio::spawn(clipboard::run(app.clone(), client.clone()));
    }

    let mgr = state.mount_manager.clone();
    let status_arc = state.status.clone();
    let app_watch = app.clone();
    let mut events_rx = client.subscribe_events();
    tokio::spawn(async move {
        let mut speed_tick = tokio::time::interval(Duration::from_secs(1));
        let mut last_r = client.total_read_bytes.load(Ordering::Relaxed);
        let mut last_w = client.total_write_bytes.load(Ordering::Relaxed);

        loop {
            tokio::select! {
                _ = client.wait_disconnected() => {
                    let state = app_watch.state::<AppState>();
                    let _mount_guard = state.mount_lock.lock().await;
                    if !mgr.unmount_if_current(&client) { break; }
                    let mut st = status_arc.write().unwrap();
                    st.mounted = false;
                    st.drive_letter = None;
                    st.read_bytes_per_sec = 0;
                    st.write_bytes_per_sec = 0;
                    let _ = app_watch.emit("status-changed", st.clone());
                    drop(st);
                    update_tray(&app_watch);
                    break;
                }
                _ = speed_tick.tick() => {
                    let now_r = client.total_read_bytes.load(Ordering::Relaxed);
                    let now_w = client.total_write_bytes.load(Ordering::Relaxed);
                    let r_rate = now_r.saturating_sub(last_r);
                    let w_rate = now_w.saturating_sub(last_w);
                    last_r = now_r;
                    last_w = now_w;
                    let mut st = status_arc.write().unwrap();
                    if !mgr.is_current(&client) { break; }
                    if st.read_bytes_per_sec != r_rate || st.write_bytes_per_sec != w_rate {
                        let was_active = st.read_bytes_per_sec > 0 || st.write_bytes_per_sec > 0;
                        st.read_bytes_per_sec = r_rate;
                        st.write_bytes_per_sec = w_rate;
                        let _ = app_watch.emit("status-changed", st.clone());
                        drop(st);
                        if was_active != (r_rate > 0 || w_rate > 0) {
                            update_tray(&app_watch);
                        }
                    }
                }
                ev = events_rx.recv() => {
                    if let Ok(payload) = ev {
                        let mut st = status_arc.write().unwrap();
                        if !mgr.is_current(&client) { break; }
                        if let Some(b) = payload.battery_pct { st.battery_pct = Some(b); }
                        if let Some(c) = payload.is_charging { st.is_charging = Some(c); }
                        if let Some(t) = payload.storage_total { st.storage_total = Some(t); }
                        if let Some(a) = payload.storage_available { st.storage_available = Some(a); }
                        if let Some(ro) = payload.readonly { st.effective_readonly = effective_ro || ro; }
                        if matches!(payload.event.as_str(), "permission_revoked" | "server_stopping" | "delete_failed" | "save_failed") {
                            st.error = Some(payload.event.clone());
                        }
                        let _ = app_watch.emit("status-changed", st.clone());
                    }
                }
            }
        }
    });

    Ok(snap)
}

#[tauri::command]
fn get_clipboard_status(state: State<'_, AppState>) -> clipboard::ClipboardStatus {
    *state.clipboard_status.read().unwrap()
}

#[tauri::command]
fn get_clipboard_pause(state: State<'_, AppState>) -> u64 {
    state.clipboard_paused_until.load(Ordering::Relaxed)
}

#[tauri::command]
fn set_clipboard_pause(state: State<'_, AppState>, paused: bool) -> u64 {
    let until = if paused { clipboard::now_ms() + 15 * 60 * 1000 } else { 0 };
    state.clipboard_paused_until.store(until, Ordering::Relaxed);
    until
}

#[tauri::command]
fn get_app_state(state: State<'_, AppState>) -> AppStatusSnapshot {
    state.status.read().unwrap().clone()
}

#[tauri::command]
fn get_config(state: State<'_, AppState>) -> AppConfig {
    state.config.read().unwrap().clone()
}

#[tauri::command]
fn update_config(app: AppHandle, state: State<'_, AppState>, new_config: AppConfig) -> Result<(), String> {
    // Settings snapshots can predate a pairing, revocation or IP change.
    let mut current = state.config.write().unwrap();
    let next = AppConfig {
        device_uuid: current.device_uuid.clone(),
        trusted_peers: current.trusted_peers.clone(),
        ..new_config
    };
    next.save(&state.data_dir)?;
    *current = next;
    drop(current);
    update_tray(&app);
    Ok(())
}

#[tauri::command]
fn set_autostart(app: AppHandle, state: State<'_, AppState>, enabled: bool) -> Result<(), String> {
    let autolaunch = app.autolaunch();
    if enabled {
        autolaunch.enable().map_err(|e| format!("enable autostart: {e}"))?;
    } else {
        let _ = autolaunch.disable();
    }
    let mut cfg = state.config.write().unwrap();
    cfg.start_with_windows = enabled;
    cfg.save(&state.data_dir)
}

#[tauri::command]
fn refresh_tray(app: AppHandle) {
    update_tray(&app);
}

#[tauri::command]
async fn trigger_discovery_scan(state: State<'_, AppState>) -> Result<Vec<DiscoveredDevice>, String> {
    state.discovery.probe_udp().await.map_err(|error| error.to_string())?;
    Ok(state.discovery.list())
}

#[tauri::command]
fn list_available_drives() -> Vec<String> {
    list_available_drive_letters()
}

#[tauri::command]
async fn pair_device(
    app: AppHandle,
    state: State<'_, AppState>,
    ip: String,
    port: u16,
    pin: String,
) -> Result<TrustedPeer, String> {
    let (uuid, name) = {
        let cfg = state.config.read().unwrap();
        (cfg.device_uuid.clone(), cfg.device_name.clone())
    };
    let app_clone = app.clone();
    let peer = pair_with_device(&ip, port, &pin, &uuid, &name, &state.identity, move |sas| {
        let _ = app_clone.emit("pairing-sas", sas);
    })
    .await
    .map_err(|e| serde_json::to_string(&e).unwrap_or(e.message))?;

    {
        let mut cfg = state.config.write().unwrap();
        cfg.upsert_peer(peer.clone());
        cfg.save(&state.data_dir)?;
    }
    Ok(peer)
}

#[tauri::command]
async fn mount_device(
    app: AppHandle,
    peer_uuid: String,
    ip_override: Option<String>,
    port_override: Option<u16>,
    drive_letter: Option<String>,
) -> Result<AppStatusSnapshot, String> {
    perform_mount(&app, peer_uuid, ip_override, port_override, drive_letter).await
}

#[tauri::command]
fn unmount_device(app: AppHandle, state: State<'_, AppState>) -> AppStatusSnapshot {
    state.manual_unmount.store(true, Ordering::Release);
    state.mount_manager.unmount();
    let mut st = state.status.write().unwrap();
    st.mounted = false;
    st.drive_letter = None;
    st.read_bytes_per_sec = 0;
    st.write_bytes_per_sec = 0;
    st.error = None;
    let snap = st.clone();
    drop(st);
    let _ = app.emit("status-changed", &snap);
    update_tray(&app);
    snap
}

#[tauri::command]
async fn unpair_device(app: AppHandle, state: State<'_, AppState>, cert_sha256: String) -> Result<AppConfig, String> {
    let _mount_guard = state.mount_lock.lock().await;
    let (config, removed_uuid) = {
        let mut current = state.config.write().unwrap();
        let Some(uuid) = current.remove_saved_peer(&state.data_dir, &cert_sha256)? else {
            return Ok(current.clone());
        };
        (current.clone(), uuid)
    };
    if state
        .mount_manager
        .mounted_peer_sha()
        .map(|s| s.eq_ignore_ascii_case(&cert_sha256))
        .unwrap_or(false)
    {
        state.mount_manager.unmount();
    }
    let mut st = state.status.write().unwrap();
    if st.connected_peer_uuid.as_deref() == Some(removed_uuid.as_str()) {
        st.mounted = false;
        st.drive_letter = None;
        st.connected_peer_uuid = None;
        st.connected_peer_name = None;
        st.connected_ip = None;
        st.battery_pct = None;
        st.is_charging = None;
        st.storage_total = None;
        st.storage_available = None;
        st.read_bytes_per_sec = 0;
        st.write_bytes_per_sec = 0;
        st.effective_readonly = config.read_only;
        st.error = None;
        let _ = app.emit("status-changed", st.clone());
        drop(st);
        update_tray(&app);
    }
    Ok(config)
}

#[tauri::command]
fn open_in_explorer(drive_letter: String) -> Result<(), String> {
    let path = if drive_letter.ends_with('\\') {
        drive_letter
    } else {
        format!("{drive_letter}\\")
    };
    std::process::Command::new("explorer.exe")
        .arg(path)
        .spawn()
        .map_err(|e| format!("open explorer: {e}"))?;
    Ok(())
}

#[tauri::command]
fn open_winfsp_download() -> Result<(), String> {
    std::process::Command::new("cmd")
        .args(["/C", "start", "", "https://winfsp.dev/rel/"])
        .spawn()
        .map_err(|e| format!("open browser: {e}"))?;
    Ok(())
}

#[tauri::command]
fn open_winfsp_source() -> Result<(), String> {
    std::process::Command::new("cmd.exe")
        .args(["/C", "start", "", "https://github.com/winfsp/winfsp"])
        .spawn()
        .map_err(|error| format!("open WinFsp repository: {error}"))?;
    Ok(())
}

pub fn run() {
    let data_dir = AppConfig::default_data_dir();
    let config = AppConfig::load_or_create(&data_dir).unwrap_or_default();
    let identity = DeviceIdentity::load_or_create(&data_dir.join("identity"), &config.device_uuid)
        .expect("Failed to initialize DriveSync TLS identity");
    let discovery = DiscoveryService::start();

    let winfsp_ok = is_winfsp_installed();
    let mount_manager = Arc::new(DriveMountManager::new());
    let status = Arc::new(RwLock::new(AppStatusSnapshot {
        winfsp_installed: winfsp_ok,
        mounted: false,
        drive_letter: None,
        connected_peer_uuid: None,
        connected_peer_name: None,
        connected_ip: None,
        battery_pct: None,
        is_charging: None,
        storage_total: None,
        storage_available: None,
        read_bytes_per_sec: 0,
        write_bytes_per_sec: 0,
        effective_readonly: config.read_only,
        error: None,
    }));

    let app_state = AppState {
        data_dir,
        config: RwLock::new(config),
        identity,
        discovery,
        mount_manager: mount_manager.clone(),
        status,
        manual_unmount: Arc::new(AtomicBool::new(false)),
        mount_lock: tokio::sync::Mutex::new(()),
        clipboard_paused_until: AtomicU64::new(0),
        clipboard_status: RwLock::new(clipboard::ClipboardStatus::default()),
    };

    tauri::Builder::default()
        .plugin(tauri_plugin_autostart::init(
            tauri_plugin_autostart::MacosLauncher::LaunchAgent,
            None,
        ))
        .manage(app_state)
        .setup(|app| {
            let handle = app.handle().clone();
            let state = app.state::<AppState>();
            let st = state.status.read().unwrap().clone();
            let lang = state.config.read().unwrap().language.clone();
            let menu = build_tray_menu(&handle, &st, &lang)?;

            let mut tray_builder = TrayIconBuilder::with_id(TRAY_ID)
                .menu(&menu)
                .tooltip("DriveSync")
                .on_menu_event(|app, event| match event.id().as_ref() {
                    "open_app" => {
                        if let Some(w) = app.get_webview_window("main") {
                            let _ = w.show();
                            let _ = w.set_focus();
                        }
                    }
                    "open_explorer" => {
                        let letter = app.state::<AppState>().status.read().unwrap().drive_letter.clone();
                        if let Some(l) = letter {
                            let _ = open_in_explorer(l);
                        }
                    }
                    "toggle_mount" => {
                        let st = app.state::<AppState>().status.read().unwrap().clone();
                        if st.mounted {
                            let state = app.state::<AppState>();
                            let _ = unmount_device(app.clone(), state);
                        } else {
                            let peer = app
                                .state::<AppState>()
                                .config
                                .read()
                                .unwrap()
                                .trusted_peers
                                .first()
                                .cloned();
                            if let Some(p) = peer {
                                let app_c = app.clone();
                                tauri::async_runtime::spawn(async move {
                                    let _ = perform_mount(&app_c, p.uuid, None, None, None).await;
                                });
                            }
                        }
                    }
                    "quit" => {
                        app.state::<AppState>().mount_manager.unmount();
                        app.exit(0);
                    }
                    _ => {}
                })
                .on_tray_icon_event(|tray, event| {
                    if let TrayIconEvent::Click {
                        button: MouseButton::Left,
                        button_state: MouseButtonState::Up,
                        ..
                    } = event
                    {
                        if let Some(w) = tray.app_handle().get_webview_window("main") {
                            let _ = w.show();
                            let _ = w.set_focus();
                        }
                    }
                });

            if let Some(icon) = app.default_window_icon() {
                tray_builder = tray_builder.icon(icon.clone());
            }
            tray_builder.build(app)?;

            // Background Auto-Mount / Auto-Reconnect loop (handles LAN <-> Hotspot IP changes)
            let app_auto = handle.clone();
            tauri::async_runtime::spawn(async move {
                let mut tick = tokio::time::interval(Duration::from_secs(4));
                loop {
                    tick.tick().await;
                    let state = app_auto.state::<AppState>();
                    let mounted = state.status.read().unwrap().mounted;
                    let manual = state.manual_unmount.load(Ordering::Acquire);
                    let (auto_mount, peers) = {
                        let cfg = state.config.read().unwrap();
                        (cfg.auto_mount, cfg.trusted_peers.clone())
                    };
                    if mounted || manual || !auto_mount || peers.is_empty() || !is_winfsp_installed() {
                        continue;
                    }
                    if state.discovery.probe_udp().await.is_err() {
                        continue;
                    }
                    let discovered = state.discovery.list();
                    for peer in peers {
                        if let Some(d) = discovered.iter().find(|d| d.id == peer.uuid) {
                            if perform_mount(&app_auto, peer.uuid, Some(d.ip.clone()), Some(d.port), None)
                                .await
                                .is_ok()
                            {
                                break;
                            }
                        }
                    }
                }
            });

            Ok(())
        })
        .on_window_event(|window, event| {
            if let WindowEvent::CloseRequested { api, .. } = event {
                let state = window.app_handle().state::<AppState>();
                let mounted = state.status.read().unwrap().mounted;
                let min_tray = state.config.read().unwrap().minimize_to_tray;
                if mounted && min_tray {
                    api.prevent_close();
                    let _ = window.hide();
                } else {
                    state.mount_manager.unmount();
                }
            }
        })
        .invoke_handler(tauri::generate_handler![
            get_app_state,
            get_clipboard_pause,
            get_clipboard_status,
            set_clipboard_pause,
            get_config,
            update_config,
            set_autostart,
            refresh_tray,
            trigger_discovery_scan,
            list_available_drives,
            pair_device,
            mount_device,
            unmount_device,
            unpair_device,
            open_in_explorer,
            open_winfsp_download,
            open_winfsp_source,
        ])
        .build(tauri::generate_context!())
        .expect("error while building DriveSync Tauri application")
        .run(move |_app, event| {
            if let tauri::RunEvent::Exit = event {
                mount_manager.unmount();
            }
        });
}
