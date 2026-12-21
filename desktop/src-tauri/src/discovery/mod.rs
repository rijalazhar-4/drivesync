mod interfaces;

use crate::config::TrustedPeer;
use crate::protocol::frame::{
    compute_sas, encode_frame, opcode, read_frame_async, sha256_hex, status, Frame,
};
use crate::protocol::models::{PairErrorResponse, PairRequest, PairSuccessResponse};
use crate::protocol::tls::{build_pairing_tls_config, DeviceIdentity};
use mdns_sd::{ServiceDaemon, ServiceEvent};
use rustls::pki_types::ServerName;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::net::{Ipv4Addr, UdpSocket};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::io::AsyncWriteExt;
use tokio::net::TcpStream;
use tokio_rustls::TlsConnector;

const MDNS_SERVICE_TYPE: &str = "_drivesync._tcp.local.";
const UDP_PROBE_PORT: u16 = 47833;
const UDP_PROBE: &[u8] = br#"{"magic":"DRIVESYNC_PROBE","ver":1}"#;
const PAIR_TIMEOUT: Duration = Duration::from_secs(180);

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DiscoveredDevice {
    pub id: String,
    pub name: String,
    pub ip: String,
    pub port: u16,
    pub source: String,
    pub last_seen_ms: u64,
}

#[derive(Debug, Deserialize)]
struct UdpHereReply {
    magic: String,
    ver: u8,
    id: String,
    name: String,
    port: u16,
}

#[derive(Debug, Clone, Serialize)]
pub struct PairError {
    pub reason: String,
    pub attempts_left: Option<u32>,
    pub message: String,
}

pub struct DiscoveryService {
    devices: Arc<RwLock<HashMap<String, DiscoveredDevice>>>,
    _mdns: Option<ServiceDaemon>,
}

impl DiscoveryService {
    pub fn start() -> Self {
        let devices = Arc::new(RwLock::new(HashMap::new()));
        let mdns = ServiceDaemon::new().ok();
        if let Some(ref daemon) = mdns {
            if let Ok(rx) = daemon.browse(MDNS_SERVICE_TYPE) {
                let dev_map = devices.clone();
                std::thread::spawn(move || {
                    while let Ok(event) = rx.recv() {
                        if let ServiceEvent::ServiceResolved(info) = event {
                            let id = info.get_property_val_str("id").unwrap_or("").to_string();
                            if id.is_empty() {
                                continue;
                            }
                            let name = info
                                .get_property_val_str("name")
                                .unwrap_or(info.get_fullname())
                                .to_string();
                            let ip = info
                                .get_addresses_v4()
                                .into_iter()
                                .next()
                                .map(|a| a.to_string())
                                .unwrap_or_default();
                            if ip.is_empty() {
                                continue;
                            }
                            let dev = DiscoveredDevice {
                                id: id.clone(),
                                name,
                                ip,
                                port: info.get_port(),
                                source: "mdns".to_string(),
                                last_seen_ms: now_ms(),
                            };
                            if let Ok(mut map) = dev_map.write() {
                                let recent_udp =
                                    map.get(&id).is_some_and(|previous: &DiscoveredDevice| {
                                        previous.source == "udp"
                                            && dev
                                                .last_seen_ms
                                                .saturating_sub(previous.last_seen_ms)
                                                < 10_000
                                    });
                                if !recent_udp {
                                    map.insert(id, dev);
                                }
                            }
                        }
                    }
                });
            }
        }
        Self {
            devices,
            _mdns: mdns,
        }
    }

    pub fn list(&self) -> Vec<DiscoveredDevice> {
        let now = now_ms();
        self.devices
            .read()
            .map(|m| {
                m.values()
                    .filter(|d| now.saturating_sub(d.last_seen_ms) < 60_000)
                    .cloned()
                    .collect()
            })
            .unwrap_or_default()
    }

    pub async fn probe_udp(&self) -> Result<(), tokio::task::JoinError> {
        let dev_map = self.devices.clone();
        tokio::task::spawn_blocking(move || {
            let mut sockets = Vec::new();
            for adapter in interfaces::ipv4_interfaces() {
                if let Some(socket) = probe_socket(adapter.ip, &adapter.targets) {
                    sockets.push(socket);
                }
            }
            if let Some(socket) = probe_socket(Ipv4Addr::UNSPECIFIED, &[Ipv4Addr::BROADCAST]) {
                sockets.push(socket);
            }
            if sockets.is_empty() {
                return;
            }
            let deadline = std::time::Instant::now() + Duration::from_millis(1500);
            let mut buf = [0u8; 1024];
            while std::time::Instant::now() < deadline {
                for socket in &sockets {
                    for _ in 0..16 {
                        let Ok((n, addr)) = socket.recv_from(&mut buf) else {
                            break;
                        };
                        if addr.port() != UDP_PROBE_PORT || !addr.is_ipv4() {
                            continue;
                        }
                        let Ok(reply) = serde_json::from_slice::<UdpHereReply>(&buf[..n]) else {
                            continue;
                        };
                        if reply.magic != "DRIVESYNC_HERE"
                            || reply.ver != 1
                            || reply.id.is_empty()
                            || reply.port == 0
                        {
                            continue;
                        }
                        let dev = DiscoveredDevice {
                            id: reply.id.clone(),
                            name: reply.name,
                            ip: addr.ip().to_string(),
                            port: reply.port,
                            source: "udp".to_string(),
                            last_seen_ms: now_ms(),
                        };
                        if let Ok(mut map) = dev_map.write() {
                            map.insert(reply.id, dev);
                        }
                    }
                }
                std::thread::sleep(Duration::from_millis(35));
            }
        })
        .await
    }
}

fn probe_socket(source: Ipv4Addr, targets: &[Ipv4Addr]) -> Option<UdpSocket> {
    let socket = UdpSocket::bind((source, 0)).ok()?;
    socket.set_broadcast(true).ok()?;
    socket.set_nonblocking(true).ok()?;
    let mut sent = false;
    for &target in targets {
        sent |= socket.send_to(UDP_PROBE, (target, UDP_PROBE_PORT)).is_ok();
    }
    sent.then_some(socket)
}

pub async fn pair_with_device<F>(
    ip: &str,
    port: u16,
    pin: &str,
    windows_uuid: &str,
    windows_name: &str,
    identity: &DeviceIdentity,
    on_sas_ready: F,
) -> Result<TrustedPeer, PairError>
where
    F: FnOnce(String),
{
    let captured_der = Arc::new(Mutex::new(None));
    let tls_cfg =
        build_pairing_tls_config(identity, captured_der.clone()).map_err(|m| PairError {
            reason: "tls_config".into(),
            attempts_left: None,
            message: m,
        })?;

    let addr = format!("{ip}:{port}");
    let tcp = tokio::time::timeout(Duration::from_secs(5), TcpStream::connect(&addr))
        .await
        .map_err(|_| PairError {
            reason: "connect_timeout".into(),
            attempts_left: None,
            message: format!("Connection timed out to {addr}"),
        })?
        .map_err(|e| PairError {
            reason: "connect_failed".into(),
            attempts_left: None,
            message: format!("Failed to connect to {addr}: {e}"),
        })?;
    let _ = tcp.set_nodelay(true);

    let connector = TlsConnector::from(tls_cfg);
    let server_name = ServerName::try_from("drivesync.local").unwrap();
    let mut tls = tokio::time::timeout(Duration::from_secs(5), connector.connect(server_name, tcp))
        .await
        .map_err(|_| PairError {
            reason: "tls_timeout".into(),
            attempts_left: None,
            message: "TLS handshake timed out".into(),
        })?
        .map_err(|e| PairError {
            reason: "tls_rejected".into(),
            attempts_left: None,
            message: format!("TLS handshake failed (is pairing window open on Android?): {e}"),
        })?;

    let android_cert_der = captured_der
        .lock()
        .unwrap()
        .clone()
        .ok_or_else(|| PairError {
            reason: "missing_peer_cert".into(),
            attempts_left: None,
            message: "Server did not provide certificate".into(),
        })?;

    let expected_sas = compute_sas(&android_cert_der, &identity.cert_der, pin);
    on_sas_ready(expected_sas.clone());

    let req_body = serde_json::to_vec(&PairRequest {
        device_uuid: windows_uuid.to_string(),
        device_name: windows_name.to_string(),
        pin: pin.to_string(),
    })
    .unwrap();
    let frame = Frame::request(opcode::PAIR_REQUEST, 1, req_body);
    let encoded = encode_frame(&frame).unwrap();
    tls.write_all(&encoded).await.map_err(|e| PairError {
        reason: "io_error".into(),
        attempts_left: None,
        message: format!("Write PAIR_REQUEST failed: {e}"),
    })?;
    tls.flush().await.map_err(|e| PairError {
        reason: "io_error".into(),
        attempts_left: None,
        message: format!("Flush PAIR_REQUEST failed: {e}"),
    })?;

    let reply = tokio::time::timeout(PAIR_TIMEOUT, read_frame_async(&mut tls))
        .await
        .map_err(|_| PairError {
            reason: "timeout".into(),
            attempts_left: None,
            message: "Pairing confirmation timed out".into(),
        })?
        .map_err(|e| PairError {
            reason: "protocol".into(),
            attempts_left: None,
            message: format!("Read PAIR_REQUEST response failed: {e}"),
        })?
        .ok_or_else(|| PairError {
            reason: "disconnected".into(),
            attempts_left: None,
            message: "Phone closed connection during pairing".into(),
        })?;

    if reply.status != status::OK {
        let parsed = serde_json::from_slice::<PairErrorResponse>(&reply.payload).ok();
        let reason = parsed
            .as_ref()
            .map(|p| p.reason.clone())
            .unwrap_or_else(|| "rejected".into());
        let attempts_left = parsed.and_then(|p| p.attempts_left);
        return Err(PairError {
            message: format!("Pairing failed: {reason}"),
            reason,
            attempts_left,
        });
    }

    let ok: PairSuccessResponse =
        serde_json::from_slice(&reply.payload).map_err(|e| PairError {
            reason: "protocol".into(),
            attempts_left: None,
            message: format!("Invalid PAIR_REQUEST response JSON: {e}"),
        })?;

    if ok.sas != expected_sas {
        return Err(PairError {
            reason: "sas_mismatch".into(),
            attempts_left: None,
            message: "Verification code (SAS) mismatch!".into(),
        });
    }

    Ok(TrustedPeer {
        uuid: ok.device_uuid,
        name: ok.device_name,
        cert_sha256: sha256_hex(&android_cert_der),
        last_ip: ip.to_string(),
        last_port: port,
        paired_at_ms: now_ms(),
    })
}

pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}
