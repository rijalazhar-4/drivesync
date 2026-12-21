use sha2::{Digest, Sha256};
use tokio::io::{AsyncRead, AsyncReadExt};

pub const MAGIC: [u8; 2] = [0x44, 0x53]; // "DS"
pub const PROTOCOL_VERSION: u8 = 0x01;
pub const HEADER_SIZE: usize = 16;
pub const MAX_PAYLOAD_LEN: usize = 4_194_304; // 4 MiB

pub const FLAG_REQUEST: u8 = 0x00;
pub const FLAG_RESPONSE: u8 = 0x01;
pub const FLAG_SERVER_PUSH: u8 = 0x02;
pub const FLAG_RESERVED_MASK: u8 = 0xFC;

pub mod opcode {
    pub const HELLO: u16 = 0x0001;
    pub const PING: u16 = 0x0002;
    pub const PAIR_REQUEST: u16 = 0x0003;
    pub const STATFS: u16 = 0x0101;
    pub const STAT: u16 = 0x0102;
    pub const READDIR: u16 = 0x0103;
    pub const OPEN: u16 = 0x0104;
    pub const CLOSE: u16 = 0x0105;
    pub const READ: u16 = 0x0106;
    pub const WRITE: u16 = 0x0107;
    pub const TRUNCATE: u16 = 0x0108;
    pub const MKDIR: u16 = 0x0109;
    pub const DELETE: u16 = 0x010A;
    pub const RENAME: u16 = 0x010B;
    pub const SET_TIMES: u16 = 0x010C;
    pub const FLUSH: u16 = 0x010D;
    pub const EVENT_PUSH: u16 = 0x0301;
    pub const CLIPBOARD_SEND: u16 = 0x0302;
}

pub mod status {
    pub const OK: u16 = 0;
    pub const NOT_FOUND: u16 = 1;
    pub const ALREADY_EXISTS: u16 = 2;
    pub const ACCESS_DENIED: u16 = 3;
    pub const NOT_EMPTY: u16 = 4;
    pub const IS_DIRECTORY: u16 = 5;
    pub const NOT_DIRECTORY: u16 = 6;
    pub const NO_SPACE: u16 = 7;
    pub const READ_ONLY: u16 = 8;
    pub const INVALID_HANDLE: u16 = 9;
    pub const IO_ERROR: u16 = 10;
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Frame {
    pub version: u8,
    pub flags: u8,
    pub opcode: u16,
    pub req_id: u32,
    pub status: u16,
    pub payload: Vec<u8>,
}

impl Frame {
    pub fn request(opcode: u16, req_id: u32, payload: Vec<u8>) -> Self {
        Self {
            version: PROTOCOL_VERSION,
            flags: FLAG_REQUEST,
            opcode,
            req_id,
            status: status::OK,
            payload,
        }
    }
}

#[derive(Debug)]
pub enum FrameError {
    BadMagic,
    UnsupportedVersion(u8),
    UnknownFlags(u8),
    PayloadTooLarge(u32),
    Truncated,
    Io(std::io::Error),
}

impl std::fmt::Display for FrameError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::BadMagic => write!(f, "bad_magic"),
            Self::UnsupportedVersion(v) => write!(f, "unsupported_version({v})"),
            Self::UnknownFlags(fl) => write!(f, "unknown_flags({fl:#x})"),
            Self::PayloadTooLarge(n) => write!(f, "payload_too_large({n})"),
            Self::Truncated => write!(f, "truncated"),
            Self::Io(e) => write!(f, "io: {e}"),
        }
    }
}

impl std::error::Error for FrameError {}

impl From<std::io::Error> for FrameError {
    fn from(e: std::io::Error) -> Self {
        Self::Io(e)
    }
}

pub fn encode_frame(frame: &Frame) -> Result<Vec<u8>, FrameError> {
    if frame.payload.len() > MAX_PAYLOAD_LEN {
        return Err(FrameError::PayloadTooLarge(frame.payload.len() as u32));
    }
    let mut out = Vec::with_capacity(HEADER_SIZE + frame.payload.len());
    out.extend_from_slice(&MAGIC);
    out.push(frame.version);
    out.push(frame.flags);
    out.extend_from_slice(&frame.opcode.to_be_bytes());
    out.extend_from_slice(&frame.req_id.to_be_bytes());
    out.extend_from_slice(&frame.status.to_be_bytes());
    out.extend_from_slice(&(frame.payload.len() as u32).to_be_bytes());
    out.extend_from_slice(&frame.payload);
    Ok(out)
}

pub fn parse_header(hdr: &[u8; HEADER_SIZE]) -> Result<(u8, u8, u16, u32, u16, usize), FrameError> {
    if hdr[0..2] != MAGIC {
        return Err(FrameError::BadMagic);
    }
    let version = hdr[2];
    if version != PROTOCOL_VERSION {
        return Err(FrameError::UnsupportedVersion(version));
    }
    let flags = hdr[3];
    if (flags & FLAG_RESERVED_MASK) != 0 {
        return Err(FrameError::UnknownFlags(flags));
    }
    let opcode = u16::from_be_bytes([hdr[4], hdr[5]]);
    let req_id = u32::from_be_bytes([hdr[6], hdr[7], hdr[8], hdr[9]]);
    let status = u16::from_be_bytes([hdr[10], hdr[11]]);
    let payload_len = u32::from_be_bytes([hdr[12], hdr[13], hdr[14], hdr[15]]);
    if (payload_len as usize) > MAX_PAYLOAD_LEN {
        return Err(FrameError::PayloadTooLarge(payload_len));
    }
    Ok((version, flags, opcode, req_id, status, payload_len as usize))
}

pub fn decode_frame_from_slice(bytes: &[u8]) -> Result<Frame, FrameError> {
    if bytes.len() < HEADER_SIZE {
        return Err(FrameError::Truncated);
    }
    let hdr: [u8; HEADER_SIZE] = bytes[..HEADER_SIZE].try_into().unwrap();
    let (version, flags, opcode, req_id, status, payload_len) = parse_header(&hdr)?;
    if bytes.len() < HEADER_SIZE + payload_len {
        return Err(FrameError::Truncated);
    }
    Ok(Frame {
        version,
        flags,
        opcode,
        req_id,
        status,
        payload: bytes[HEADER_SIZE..HEADER_SIZE + payload_len].to_vec(),
    })
}

pub async fn read_frame_async<R: AsyncRead + Unpin>(reader: &mut R) -> Result<Option<Frame>, FrameError> {
    let mut hdr = [0u8; HEADER_SIZE];
    match reader.read_exact(&mut hdr[..1]).await {
        Ok(_) => {}
        Err(e) if e.kind() == std::io::ErrorKind::UnexpectedEof => return Ok(None),
        Err(e) => return Err(FrameError::Io(e)),
    }
    reader.read_exact(&mut hdr[1..]).await?;
    let (version, flags, opcode, req_id, status, payload_len) = parse_header(&hdr)?;
    let mut payload = vec![0u8; payload_len];
    if payload_len > 0 {
        reader.read_exact(&mut payload).await?;
    }
    Ok(Some(Frame {
        version,
        flags,
        opcode,
        req_id,
        status,
        payload,
    }))
}

pub fn sha256_hex(bytes: &[u8]) -> String {
    let digest = Sha256::digest(bytes);
    let mut s = String::with_capacity(64);
    for b in digest {
        use std::fmt::Write;
        let _ = write!(&mut s, "{:02x}", b);
    }
    s
}

pub fn compute_sas(android_cert_der: &[u8], windows_cert_der: &[u8], pin: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(android_cert_der);
    hasher.update(windows_cert_der);
    hasher.update(pin.as_bytes());
    let digest = hasher.finalize();
    let num = u32::from_be_bytes([digest[0], digest[1], digest[2], digest[3]]);
    format!("{:06}", num % 1_000_000)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocol::models::{decode_write_response, encode_read_request, encode_write_request};
    use std::path::PathBuf;

    fn vector_path(name: &str) -> PathBuf {
        PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("../../protocol/test-vectors")
            .join(name)
    }

    fn hex_to_bytes(hex: &str) -> Vec<u8> {
        (0..hex.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap())
            .collect()
    }

    #[test]
    fn validates_all_frame_test_vectors() {
        let raw = std::fs::read_to_string(vector_path("frames.json")).unwrap();
        let root: serde_json::Value = serde_json::from_str(&raw).unwrap();

        let valid = root["valid"].as_array().unwrap();
        assert_eq!(valid.len(), 8);
        for v in valid {
            let name = v["name"].as_str().unwrap();
            let hdr = &v["header"];
            let expected = hex_to_bytes(v["frame_hex"].as_str().unwrap());

            let decoded = decode_frame_from_slice(&expected).expect(name);
            assert_eq!(decoded.version, hdr["version"].as_u64().unwrap() as u8, "{name}");
            assert_eq!(decoded.flags, hdr["flags"].as_u64().unwrap() as u8, "{name}");
            assert_eq!(decoded.opcode, hdr["opcode"].as_u64().unwrap() as u16, "{name}");
            assert_eq!(decoded.req_id, hdr["req_id"].as_u64().unwrap() as u32, "{name}");
            assert_eq!(decoded.status, hdr["status"].as_u64().unwrap() as u16, "{name}");
            assert_eq!(decoded.payload.len(), hdr["payload_len"].as_u64().unwrap() as usize, "{name}");

            if let Some(s) = v.get("payload_utf8").and_then(|x| x.as_str()) {
                assert_eq!(std::str::from_utf8(&decoded.payload).unwrap(), s, "{name}");
            }
            if let Some(h) = v.get("payload_hex").and_then(|x| x.as_str()) {
                assert_eq!(decoded.payload, hex_to_bytes(h), "{name}");
            }

            assert_eq!(encode_frame(&decoded).unwrap(), expected, "{name} re-encode");

            if name == "read_request_gt_4gb" {
                assert_eq!(encode_read_request(42, 5_000_000_000, 262_144).to_vec(), decoded.payload);
            } else if name == "write_request" {
                assert_eq!(encode_write_request(42, 1024, b"DriveSync!"), decoded.payload);
            } else if name == "write_response" {
                assert_eq!(decode_write_response(&decoded.payload).unwrap(), 10);
            }
        }

        let invalid = root["invalid"].as_array().unwrap();
        assert_eq!(invalid.len(), 4);
        for inv in invalid {
            let name = inv["name"].as_str().unwrap();
            let expected_err = inv["expected_error"].as_str().unwrap();
            let bytes = hex_to_bytes(inv["frame_hex"].as_str().unwrap());
            let err = decode_frame_from_slice(&bytes).unwrap_err();
            let actual = match err {
                FrameError::BadMagic => "bad_magic",
                FrameError::UnsupportedVersion(_) => "unsupported_version",
                FrameError::UnknownFlags(_) => "unknown_flags",
                FrameError::PayloadTooLarge(_) => "payload_too_large",
                _ => "other",
            };
            assert_eq!(actual, expected_err, "{name}");
        }
    }

    #[test]
    fn validates_all_sas_test_vectors() {
        let raw = std::fs::read_to_string(vector_path("sas.json")).unwrap();
        let root: serde_json::Value = serde_json::from_str(&raw).unwrap();
        let vectors = root["vectors"].as_array().unwrap();
        assert!(vectors.len() >= 3);
        for v in vectors {
            let name = v["name"].as_str().unwrap();
            let a = hex_to_bytes(v["android_cert_der_hex"].as_str().unwrap());
            let w = hex_to_bytes(v["windows_cert_der_hex"].as_str().unwrap());
            let pin = v["pin"].as_str().unwrap();
            let expected = v["sas"].as_str().unwrap();
            assert_eq!(compute_sas(&a, &w, pin), expected, "{name}");
        }
    }
}
