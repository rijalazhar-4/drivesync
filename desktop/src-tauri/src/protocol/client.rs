use crate::protocol::frame::{
    encode_frame, opcode, read_frame_async, status, Frame, FLAG_SERVER_PUSH,
};
use crate::protocol::models::*;
use crate::protocol::tls::{build_authenticated_tls_config, DeviceIdentity};
use rustls::pki_types::ServerName;
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::io::AsyncWriteExt;
use tokio::net::TcpStream;
use tokio::sync::{broadcast, mpsc, oneshot, Notify, Semaphore};
use tokio_rustls::TlsConnector;

const CONNECT_TIMEOUT: Duration = Duration::from_secs(5);
const VFS_RPC_TIMEOUT: Duration = Duration::from_secs(10);
const HEARTBEAT_INTERVAL: Duration = Duration::from_secs(5);
const DISCONNECT_TIMEOUT_MS: u64 = 15_000;
const MAX_IN_FLIGHT: usize = 32;

#[derive(Debug, Clone)]
pub enum ClientError {
    RemoteStatus(u16, String),
    Disconnected,
    Timeout,
    Protocol(String),
}

impl std::fmt::Display for ClientError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::RemoteStatus(code, msg) => write!(f, "remote status {code}: {msg}"),
            Self::Disconnected => write!(f, "disconnected"),
            Self::Timeout => write!(f, "rpc timeout"),
            Self::Protocol(s) => write!(f, "protocol: {s}"),
        }
    }
}

pub struct DriveSyncClient {
    tx: mpsc::Sender<Vec<u8>>,
    pending: Arc<Mutex<HashMap<u32, oneshot::Sender<Result<Frame, ClientError>>>>>,
    next_req_id: AtomicU32,
    in_flight: Arc<Semaphore>,
    connected: Arc<AtomicBool>,
    disconnect_notify: Arc<Notify>,
    events_tx: broadcast::Sender<EventPushPayload>,
    pub total_read_bytes: Arc<AtomicU64>,
    pub total_write_bytes: Arc<AtomicU64>,
}

impl DriveSyncClient {
    pub async fn connect(
        ip: &str,
        port: u16,
        identity: &DeviceIdentity,
        expected_peer_sha256: &str,
    ) -> Result<Arc<Self>, String> {
        let tls_cfg = build_authenticated_tls_config(identity, expected_peer_sha256)?;
        let addr = format!("{ip}:{port}");
        let tcp = tokio::time::timeout(CONNECT_TIMEOUT, TcpStream::connect(&addr))
            .await
            .map_err(|_| format!("connect timeout to {addr}"))?
            .map_err(|e| format!("tcp connect {addr}: {e}"))?;
        let _ = tcp.set_nodelay(true);

        let connector = TlsConnector::from(tls_cfg);
        let server_name = ServerName::try_from("drivesync.local").unwrap();
        let tls_stream = tokio::time::timeout(CONNECT_TIMEOUT, connector.connect(server_name, tcp))
            .await
            .map_err(|_| "tls handshake timeout".to_string())?
            .map_err(|e| format!("tls handshake: {e}"))?;

        let (mut reader, mut writer) = tokio::io::split(tls_stream);
        let (tx, mut rx) = mpsc::channel::<Vec<u8>>(64);
        let pending: Arc<Mutex<HashMap<u32, oneshot::Sender<Result<Frame, ClientError>>>>> =
            Arc::new(Mutex::new(HashMap::new()));
        let connected = Arc::new(AtomicBool::new(true));
        let disconnect_notify = Arc::new(Notify::new());
        let (events_tx, _) = broadcast::channel::<EventPushPayload>(32);

        let start_instant = Instant::now();
        let last_rx_ms = Arc::new(AtomicU64::new(0));

        // Writer task
        let conn_w = connected.clone();
        let pend_w = pending.clone();
        let disc_w = disconnect_notify.clone();
        tokio::spawn(async move {
            let disconnected = disc_w.notified();
            if conn_w.load(Ordering::Acquire) {
                tokio::select! {
                    _ = disconnected => {}
                    _ = async {
                        while let Some(bytes) = rx.recv().await {
                            if writer.write_all(&bytes).await.is_err() || writer.flush().await.is_err() {
                                break;
                            }
                        }
                    } => {}
                }
            }
            mark_disconnected(&conn_w, &pend_w, &disc_w);
            let _ = tokio::time::timeout(CONNECT_TIMEOUT, writer.shutdown()).await;
        });

        // Reader task
        let conn_r = connected.clone();
        let pend_r = pending.clone();
        let disc_r = disconnect_notify.clone();
        let events_r = events_tx.clone();
        let last_rx_r = last_rx_ms.clone();
        tokio::spawn(async move {
            loop {
                match read_frame_async(&mut reader).await {
                    Ok(Some(frame)) => {
                        last_rx_r.store(start_instant.elapsed().as_millis() as u64, Ordering::Relaxed);
                        if (frame.flags & FLAG_SERVER_PUSH) != 0 {
                            if frame.opcode == opcode::EVENT_PUSH {
                                if let Ok(ev) = serde_json::from_slice::<EventPushPayload>(&frame.payload) {
                                    let _ = events_r.send(ev);
                                }
                            }
                            continue;
                        }
                        if let Ok(mut map) = pend_r.lock() {
                            if let Some(waiter) = map.remove(&frame.req_id) {
                                let _ = waiter.send(Ok(frame));
                            }
                        }
                    }
                    Ok(None) | Err(_) => break,
                }
            }
            mark_disconnected(&conn_r, &pend_r, &disc_r);
        });

        let client = Arc::new(Self {
            tx,
            pending,
            next_req_id: AtomicU32::new(1), // Windows always uses odd req_id (1, 3, 5, ...)
            in_flight: Arc::new(Semaphore::new(MAX_IN_FLIGHT)),
            connected,
            disconnect_notify,
            events_tx,
            total_read_bytes: Arc::new(AtomicU64::new(0)),
            total_write_bytes: Arc::new(AtomicU64::new(0)),
        });

        // Heartbeat task (PING every 5s, disconnect if >15s silent)
        let hb_client = Arc::downgrade(&client);
        let last_rx_hb = last_rx_ms;
        tokio::spawn(async move {
            let mut interval = tokio::time::interval(HEARTBEAT_INTERVAL);
            interval.tick().await; // skip immediate tick
            loop {
                interval.tick().await;
                let Some(c) = hb_client.upgrade() else { break };
                if !c.is_connected() {
                    break;
                }
                let elapsed = start_instant.elapsed().as_millis() as u64;
                let silent_ms = elapsed.saturating_sub(last_rx_hb.load(Ordering::Relaxed));
                if silent_ms >= DISCONNECT_TIMEOUT_MS {
                    c.disconnect();
                    break;
                }
                if c.ping().await.is_err() {
                    c.disconnect();
                    break;
                }
            }
        });

        Ok(client)
    }

    pub fn is_connected(&self) -> bool {
        self.connected.load(Ordering::Acquire)
    }

    pub fn disconnect(&self) {
        mark_disconnected(&self.connected, &self.pending, &self.disconnect_notify);
    }

    pub fn report_fs_error(&self, event: &str) {
        let _ = self.events_tx.send(EventPushPayload {
            event: event.to_owned(),
            ..Default::default()
        });
    }

    pub fn subscribe_events(&self) -> broadcast::Receiver<EventPushPayload> {
        self.events_tx.subscribe()
    }

    pub async fn wait_disconnected(&self) {
        let notified = self.disconnect_notify.notified();
        if self.is_connected() {
            notified.await;
        }
    }

    pub async fn request(&self, op: u16, payload: Vec<u8>, timeout: Duration) -> Result<Frame, ClientError> {
        if !self.is_connected() {
            return Err(ClientError::Disconnected);
        }
        let deadline = tokio::time::Instant::now() + timeout;
        let _permit = tokio::time::timeout_at(deadline, self.in_flight.acquire())
            .await
            .map_err(|_| ClientError::Timeout)?
            .map_err(|_| ClientError::Disconnected)?;

        let req_id = self.next_req_id.fetch_add(2, Ordering::Relaxed);
        let frame = Frame::request(op, req_id, payload);
        let encoded = encode_frame(&frame).map_err(|e| ClientError::Protocol(e.to_string()))?;

        let (res_tx, res_rx) = oneshot::channel();
        {
            let mut map = self.pending.lock().unwrap();
            if !self.is_connected() {
                return Err(ClientError::Disconnected);
            }
            map.insert(req_id, res_tx);
        }

        if !matches!(tokio::time::timeout_at(deadline, self.tx.send(encoded)).await, Ok(Ok(()))) {
            self.pending.lock().unwrap().remove(&req_id);
            self.disconnect();
            return Err(ClientError::Disconnected);
        }

        match tokio::time::timeout_at(deadline, res_rx).await {
            Ok(Ok(Ok(reply))) => {
                if reply.status == status::OK {
                    Ok(reply)
                } else {
                    let msg = serde_json::from_slice::<ErrorMessagePayload>(&reply.payload)
                        .map(|e| e.message)
                        .unwrap_or_default();
                    Err(ClientError::RemoteStatus(reply.status, msg))
                }
            }
            Ok(Ok(Err(e))) => Err(e),
            Ok(Err(_)) => Err(ClientError::Disconnected),
            Err(_) => {
                self.pending.lock().unwrap().remove(&req_id);
                Err(ClientError::Timeout)
            }
        }
    }

    async fn json_rpc<Req: serde::Serialize, Res: serde::de::DeserializeOwned>(
        &self,
        op: u16,
        req: &Req,
    ) -> Result<Res, ClientError> {
        let body = serde_json::to_vec(req).map_err(|e| ClientError::Protocol(e.to_string()))?;
        let reply = self.request(op, body, VFS_RPC_TIMEOUT).await?;
        serde_json::from_slice(&reply.payload).map_err(|e| ClientError::Protocol(e.to_string()))
    }

    async fn json_rpc_empty<Req: serde::Serialize>(&self, op: u16, req: &Req) -> Result<(), ClientError> {
        let body = serde_json::to_vec(req).map_err(|e| ClientError::Protocol(e.to_string()))?;
        self.request(op, body, VFS_RPC_TIMEOUT).await?;
        Ok(())
    }

    pub async fn hello(&self, req: &HelloRequest) -> Result<HelloResponse, ClientError> {
        self.json_rpc(opcode::HELLO, req).await
    }

    pub async fn ping(&self) -> Result<(), ClientError> {
        self.request(opcode::PING, Vec::new(), Duration::from_secs(5)).await?;
        Ok(())
    }

    pub async fn statfs(&self) -> Result<StatFsResponse, ClientError> {
        let reply = self.request(opcode::STATFS, Vec::new(), VFS_RPC_TIMEOUT).await?;
        serde_json::from_slice(&reply.payload).map_err(|e| ClientError::Protocol(e.to_string()))
    }

    pub async fn stat(&self, path: &str) -> Result<FileMeta, ClientError> {
        self.json_rpc(opcode::STAT, &StatRequest { path: path.to_string() }).await
    }

    pub async fn readdir(&self, path: &str, cursor: usize, limit: usize) -> Result<ReadDirResponse, ClientError> {
        self.json_rpc(
            opcode::READDIR,
            &ReadDirRequest {
                path: path.to_string(),
                cursor,
                limit,
            },
        )
        .await
    }

    pub async fn open(&self, req: &OpenRequest) -> Result<OpenResponse, ClientError> {
        self.json_rpc(opcode::OPEN, req).await
    }

    pub async fn close(&self, handle_id: u32, abort: bool) -> Result<(), ClientError> {
        self.json_rpc_empty(opcode::CLOSE, &CloseRequest { handle_id, abort }).await
    }

    pub async fn read(&self, handle_id: u32, offset: u64, length: u32) -> Result<Vec<u8>, ClientError> {
        let payload = encode_read_request(handle_id, offset, length).to_vec();
        let reply = self.request(opcode::READ, payload, VFS_RPC_TIMEOUT).await?;
        self.total_read_bytes.fetch_add(reply.payload.len() as u64, Ordering::Relaxed);
        Ok(reply.payload)
    }

    pub async fn write(&self, handle_id: u32, offset: u64, data: &[u8]) -> Result<u32, ClientError> {
        let payload = encode_write_request(handle_id, offset, data);
        let reply = self.request(opcode::WRITE, payload, VFS_RPC_TIMEOUT).await?;
        let written = decode_write_response(&reply.payload).map_err(ClientError::Protocol)?;
        if written as usize != data.len() {
            return Err(ClientError::Protocol("Short write".into()));
        }
        self.total_write_bytes.fetch_add(written as u64, Ordering::Relaxed);
        Ok(written)
    }

    pub async fn truncate(&self, req: &TruncateRequest) -> Result<(), ClientError> {
        self.json_rpc_empty(opcode::TRUNCATE, req).await
    }

    pub async fn mkdir(&self, path: &str) -> Result<FileMeta, ClientError> {
        self.json_rpc(opcode::MKDIR, &MkdirRequest { path: path.to_string() }).await
    }

    pub async fn delete(&self, path: &str, recursive: bool) -> Result<(), ClientError> {
        self.json_rpc_empty(
            opcode::DELETE,
            &DeleteRequest {
                path: path.to_string(),
                recursive,
            },
        )
        .await
    }

    pub async fn rename(&self, from: &str, to: &str, replace_if_exists: bool) -> Result<(), ClientError> {
        self.json_rpc_empty(
            opcode::RENAME,
            &RenameRequest {
                from: from.to_string(),
                to: to.to_string(),
                replace_if_exists,
            },
        )
        .await
    }

    pub async fn set_times(&self, path: &str, mtime_ms: Option<i64>, atime_ms: Option<i64>) -> Result<(), ClientError> {
        self.json_rpc_empty(
            opcode::SET_TIMES,
            &SetTimesRequest {
                path: path.to_string(),
                mtime_ms,
                atime_ms,
            },
        )
        .await
    }

    pub async fn flush(&self, handle_id: u32) -> Result<(), ClientError> {
        self.json_rpc_empty(opcode::FLUSH, &FlushRequest { handle_id }).await
    }
}

fn mark_disconnected(
    connected: &AtomicBool,
    pending: &Mutex<HashMap<u32, oneshot::Sender<Result<Frame, ClientError>>>>,
    notify: &Notify,
) {
    if connected.swap(false, Ordering::AcqRel) {
        if let Ok(mut map) = pending.lock() {
            for (_, tx) in map.drain() {
                let _ = tx.send(Err(ClientError::Disconnected));
            }
        }
        notify.notify_waiters();
    }
}
