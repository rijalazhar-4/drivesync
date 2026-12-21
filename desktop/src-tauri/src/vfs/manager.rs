use crate::protocol::client::DriveSyncClient;
use crate::vfs::drive_fs::DriveSyncFs;
use std::path::PathBuf;
use std::os::windows::ffi::OsStrExt;
use std::sync::{Arc, Mutex, OnceLock};
use tokio::runtime::Handle;
use windows_sys::Win32::Storage::FileSystem::GetLogicalDrives;
use winfsp::host::{FileSystemHost, VolumeParams};
use winfsp::FspInit;

static WINFSP_INIT: OnceLock<FspInit> = OnceLock::new();

pub fn is_winfsp_installed() -> bool {
    ensure_winfsp_init().is_ok()
}

pub fn ensure_winfsp_init() -> Result<(), String> {
    use windows_sys::Win32::System::LibraryLoader::{LoadLibraryExW, LOAD_LIBRARY_SEARCH_SYSTEM32, LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR};
    if WINFSP_INIT.get().is_some() { return Ok(()); }
    // Use the installed runtime with the bundled SDK. WinFsp's runtime-only
    // installer does not include the headers required by the crate's system feature.
    let dir = [r"SOFTWARE\WOW6432Node\WinFsp", r"SOFTWARE\WinFsp"]
        .iter()
        .find_map(|key| windows_registry::LOCAL_MACHINE.open(*key).ok()?.get_string("InstallDir").ok())
        .ok_or("WinFsp installation not found")?;
    let dll = PathBuf::from(dir).join("bin").join("winfsp-x64.dll");
    if !dll.is_absolute() || !dll.is_file() { return Err("WinFsp runtime not found".into()); }
    let path: Vec<u16> = dll.as_os_str().encode_wide().chain(Some(0)).collect();
    // Keep the module loaded for the lifetime of all WinFsp callbacks.
    let module = unsafe {
        LoadLibraryExW(path.as_ptr(), std::ptr::null_mut(),
            LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_SYSTEM32)
    };
    if module.is_null() { return Err(std::io::Error::last_os_error().to_string()); }
    let token = winfsp::winfsp_init().map_err(|e| format!("winfsp_init failed: {e:?}"))?;
    let _ = WINFSP_INIT.set(token);
    Ok(())
}

pub fn list_available_drive_letters() -> Vec<String> {
    let mask = unsafe { GetLogicalDrives() };
    let mut out = Vec::new();
    // D: (bit 3) through Z: (bit 25)
    for bit in 3u32..=25u32 {
        if (mask & (1u32 << bit)) == 0 {
            let letter = (b'A' + bit as u8) as char;
            out.push(format!("{letter}:"));
        }
    }
    out
}

pub fn pick_default_drive_letter(preferred: Option<&str>) -> Option<String> {
    let avail = list_available_drive_letters();
    if let Some(pref) = preferred {
        let norm = pref.trim().to_uppercase();
        if avail.iter().any(|d| d == &norm) {
            return Some(norm);
        }
    }
    // First free starting from P:..=Z:, then D:..=O:
    avail
        .iter()
        .find(|d| d.as_bytes()[0] >= b'P')
        .or_else(|| avail.first())
        .cloned()
}

struct ActiveMount {
    host: FileSystemHost<DriveSyncFs>,
    drive_letter: String,
    peer_sha256: String,
    client: Arc<DriveSyncClient>,
}

pub struct DriveMountManager {
    active: Mutex<Option<ActiveMount>>,
}

impl DriveMountManager {
    pub fn new() -> Self {
        Self {
            active: Mutex::new(None),
        }
    }

    pub fn mount(
        &self,
        client: Arc<DriveSyncClient>,
        rt: Handle,
        peer_sha256: String,
        volume_label: String,
        drive_letter: String,
        read_only: bool,
    ) -> Result<(), String> {
        ensure_winfsp_init()?;
        self.unmount();

        let mut params = VolumeParams::new();
        params
            .sector_size(4096)
            .sectors_per_allocation_unit(1)
            .case_sensitive_search(false)
            .case_preserved_names(true)
            .unicode_on_disk(true)
            .persistent_acls(false)
            // Android publishes staged writes on CLOSE. Avoid retaining closed
            // files on the Windows standby list after the user finishes a copy.
            .flush_and_purge_on_cleanup(true)
            .post_cleanup_when_modified_only(true)
            .file_info_timeout(1000)
            .read_only_volume(read_only)
            .filesystem_name("DriveSync");

        let fs = DriveSyncFs::new(client.clone(), rt, volume_label, read_only);
        let mut host: FileSystemHost<DriveSyncFs> = FileSystemHost::new(params, fs)
            .map_err(|e| format!("FileSystemHost::new failed: {e:?}"))?;
        host.mount(drive_letter.as_str())
            .map_err(|e| format!("WinFsp mount {drive_letter} failed: {e:?}"))?;
        host.start()
            .map_err(|e| format!("WinFsp start {drive_letter} failed: {e:?}"))?;

        *self.active.lock().unwrap() = Some(ActiveMount {
            host,
            drive_letter,
            peer_sha256,
            client,
        });
        Ok(())
    }

    // A delayed disconnect from the previous session must not unmount its replacement.
    pub fn unmount_if_current(&self, client: &Arc<DriveSyncClient>) -> bool {
        let mut active = self.active.lock().unwrap();
        if !active.as_ref().is_some_and(|m| Arc::ptr_eq(&m.client, client)) {
            return false;
        }
        if let Some(mut m) = active.take() {
            m.host.unmount();
            m.host.stop();
        }
        true
    }

    pub fn unmount(&self) {
        if let Some(mut m) = self.active.lock().unwrap().take() {
            m.host.unmount();
            m.host.stop();
            m.client.disconnect();
        }
    }

    pub fn mounted_drive_letter(&self) -> Option<String> {
        self.active.lock().unwrap().as_ref().map(|m| m.drive_letter.clone())
    }

    pub fn mounted_peer_sha(&self) -> Option<String> {
        self.active.lock().unwrap().as_ref().map(|m| m.peer_sha256.clone())
    }

    pub fn is_current(&self, client: &Arc<DriveSyncClient>) -> bool {
        self.active.lock().unwrap().as_ref().is_some_and(|m| Arc::ptr_eq(&m.client, client))
    }
}
