use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HelloRequest {
    pub protocol_version: u8,
    pub device_uuid: String,
    pub device_name: String,
    pub app_version: String,
    pub client_readonly: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HelloResponse {
    pub protocol_version: u8,
    pub device_uuid: String,
    pub device_name: String,
    pub app_version: String,
    pub readonly: bool,
    pub capabilities: Vec<String>,
    pub battery_pct: i32,
    pub is_charging: bool,
    pub storage_total: u64,
    pub storage_available: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairRequest {
    pub device_uuid: String,
    pub device_name: String,
    pub pin: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairSuccessResponse {
    pub device_uuid: String,
    pub device_name: String,
    pub sas: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairErrorResponse {
    pub reason: String,
    pub attempts_left: Option<u32>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct StatFsResponse {
    pub total_bytes: u64,
    pub available_bytes: u64,
    pub used_bytes: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct StatRequest {
    pub path: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FileMeta {
    pub name: String,
    pub size: u64,
    pub allocation_size: u64,
    pub is_dir: bool,
    pub mtime_ms: i64,
    pub ctime_ms: i64,
    pub atime_ms: i64,
    pub readonly: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ReadDirRequest {
    pub path: String,
    pub cursor: usize,
    pub limit: usize,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ReadDirResponse {
    pub entries: Vec<FileMeta>,
    pub has_more: bool,
    pub next_cursor: usize,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct OpenRequest {
    pub path: String,
    pub read: bool,
    pub write: bool,
    pub create: bool,
    pub create_new: bool,
    pub truncate: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct OpenResponse {
    pub handle_id: u32,
    pub meta: FileMeta,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CloseRequest {
    #[serde(default)]
    pub abort: bool,
    pub handle_id: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TruncateRequest {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub handle_id: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub path: Option<String>,
    pub new_size: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MkdirRequest {
    pub path: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DeleteRequest {
    pub path: String,
    pub recursive: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RenameRequest {
    pub from: String,
    pub to: String,
    pub replace_if_exists: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SetTimesRequest {
    pub path: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub mtime_ms: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub atime_ms: Option<i64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FlushRequest {
    pub handle_id: u32,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct EventPushPayload {
    pub event: String,
    pub battery_pct: Option<i32>,
    pub is_charging: Option<bool>,
    pub storage_total: Option<u64>,
    pub storage_available: Option<u64>,
    pub readonly: Option<bool>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ErrorMessagePayload {
    pub message: String,
}

pub fn encode_read_request(handle_id: u32, offset: u64, length: u32) -> [u8; 16] {
    let mut out = [0u8; 16];
    out[0..4].copy_from_slice(&handle_id.to_be_bytes());
    out[4..12].copy_from_slice(&offset.to_be_bytes());
    out[12..16].copy_from_slice(&length.to_be_bytes());
    out
}

pub fn encode_write_request(handle_id: u32, offset: u64, data: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(12 + data.len());
    out.extend_from_slice(&handle_id.to_be_bytes());
    out.extend_from_slice(&offset.to_be_bytes());
    out.extend_from_slice(data);
    out
}

pub fn decode_write_response(payload: &[u8]) -> Result<u32, String> {
    if payload.len() != 4 {
        return Err(format!("invalid write response length: {}", payload.len()));
    }
    Ok(u32::from_be_bytes([payload[0], payload[1], payload[2], payload[3]]))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn legacy_close_commits_and_explicit_abort_roundtrips() {
        let close: CloseRequest = serde_json::from_str(r#"{"handle_id":7}"#).unwrap();
        assert!(!close.abort);
        let abort = CloseRequest { abort: true, ..close };
        assert_eq!(serde_json::to_value(abort).unwrap(), serde_json::json!({"handle_id":7,"abort":true}));
    }
}
