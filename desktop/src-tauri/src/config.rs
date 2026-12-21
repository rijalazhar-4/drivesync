use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct TrustedPeer {
    pub uuid: String,
    pub name: String,
    pub cert_sha256: String,
    pub last_ip: String,
    pub last_port: u16,
    pub paired_at_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct AppConfig {
    pub device_uuid: String,
    pub device_name: String,
    pub trusted_peers: Vec<TrustedPeer>,
    pub default_drive_letter: Option<String>,
    pub auto_mount: bool,
    pub clipboard_send: bool,
    pub clipboard_receive: bool,
    pub read_only: bool,
    pub language: String,
    pub theme: String,
    pub minimize_to_tray: bool,
    pub start_with_windows: bool,
}

impl Default for AppConfig {
    fn default() -> Self {
        let host = std::env::var("COMPUTERNAME")
            .ok()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| "Windows-PC".to_string());
        Self {
            device_uuid: Uuid::new_v4().to_string(),
            device_name: host,
            trusted_peers: Vec::new(),
            default_drive_letter: None,
            auto_mount: true,
            clipboard_send: false,
            clipboard_receive: false,
            read_only: false,
            language: "auto".to_string(),
            theme: "system".to_string(),
            minimize_to_tray: true,
            start_with_windows: false,
        }
    }
}

impl AppConfig {
    pub fn default_data_dir() -> PathBuf {
        let base = std::env::var("LOCALAPPDATA")
            .map(PathBuf::from)
            .unwrap_or_else(|_| std::env::temp_dir());
        base.join("DriveSync")
    }

    pub fn load_or_create(data_dir: &Path) -> Result<Self, String> {
        fs::create_dir_all(data_dir).map_err(|e| format!("create data dir: {e}"))?;
        let path = data_dir.join("config.json");
        if path.exists() {
            let raw = fs::read_to_string(&path).map_err(|e| format!("read config: {e}"))?;
            if let Ok(cfg) = serde_json::from_str::<AppConfig>(&raw) {
                return Ok(cfg);
            }
        }
        let cfg = AppConfig::default();
        cfg.save(data_dir)?;
        Ok(cfg)
    }

    pub fn save(&self, data_dir: &Path) -> Result<(), String> {
        fs::create_dir_all(data_dir).map_err(|e| format!("create data dir: {e}"))?;
        let path = data_dir.join("config.json");
        let tmp = data_dir.join("config.json.tmp");
        let data = serde_json::to_string_pretty(self).map_err(|e| format!("serialize config: {e}"))?;
        fs::write(&tmp, data).map_err(|e| format!("write tmp config: {e}"))?;
        // Windows rename replaces an existing file. Never delete a good config on failure.
        fs::rename(&tmp, &path).map_err(|e| format!("rename config: {e}"))?;
        Ok(())
    }

    pub fn upsert_peer(&mut self, peer: TrustedPeer) {
        self.trusted_peers.retain(|p| {
            !p.cert_sha256.eq_ignore_ascii_case(&peer.cert_sha256) && p.uuid != peer.uuid
        });
        self.trusted_peers.push(peer);
    }

    pub fn remove_saved_peer(&mut self, data_dir: &Path, cert_sha256: &str) -> Result<Option<String>, String> {
        let Some(peer) = self.find_peer_by_sha(cert_sha256) else {
            return Ok(None);
        };
        let uuid = peer.uuid.clone();
        let mut next = self.clone();
        next.trusted_peers
            .retain(|p| !p.cert_sha256.eq_ignore_ascii_case(cert_sha256));
        next.save(data_dir)?;
        *self = next;
        Ok(Some(uuid))
    }

    pub fn find_peer_by_uuid(&self, uuid: &str) -> Option<&TrustedPeer> {
        self.trusted_peers.iter().find(|p| p.uuid == uuid)
    }

    pub fn find_peer_by_sha(&self, cert_sha256: &str) -> Option<&TrustedPeer> {
        self.trusted_peers
            .iter()
            .find(|p| p.cert_sha256.eq_ignore_ascii_case(cert_sha256))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocol::tls::DeviceIdentity;

    #[test]
    fn atomic_config_and_identity_roundtrip() {
        let dir = std::env::temp_dir().join(format!("drivesync-cfg-test-{}", Uuid::new_v4()));
        let mut cfg = AppConfig::load_or_create(&dir).unwrap();
        let peer = TrustedPeer {
            uuid: "android-1".into(),
            name: "Pixel 8".into(),
            cert_sha256: "abcdef0123456789".into(),
            last_ip: "192.168.1.50".into(),
            last_port: 47832,
            paired_at_ms: 1700000000000,
        };
        cfg.upsert_peer(peer.clone());
        cfg.save(&dir).unwrap();

        let reloaded = AppConfig::load_or_create(&dir).unwrap();
        assert_eq!(reloaded.device_uuid, cfg.device_uuid);
        assert_eq!(reloaded.find_peer_by_uuid("android-1"), Some(&peer));

        let id1 = DeviceIdentity::load_or_create(&dir.join("identity"), &cfg.device_uuid).unwrap();
        let id2 = DeviceIdentity::load_or_create(&dir.join("identity"), &cfg.device_uuid).unwrap();
        assert_eq!(id1.fingerprint_sha256, id2.fingerprint_sha256);
        assert_eq!(id1.cert_der, id2.cert_der);

        let blocked = dir.join("config.json.tmp");
        fs::create_dir(&blocked).unwrap();
        assert!(cfg.remove_saved_peer(&dir, "ABCDEF0123456789").is_err());
        assert_eq!(cfg.find_peer_by_uuid("android-1"), Some(&peer));
        fs::remove_dir(&blocked).unwrap();

        assert_eq!(
            cfg.remove_saved_peer(&dir, "ABCDEF0123456789").unwrap().as_deref(),
            Some("android-1")
        );
        let reloaded = AppConfig::load_or_create(&dir).unwrap();
        assert!(reloaded.find_peer_by_uuid("android-1").is_none());

        let _ = fs::remove_dir_all(&dir);
    }
}
