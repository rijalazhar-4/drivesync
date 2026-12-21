mod windows;

use crate::protocol::{client::DriveSyncClient, frame::opcode};
use crate::AppState;
use serde::Serialize;
use sha2::{Digest, Sha256};
use std::{
    sync::{atomic::Ordering, Arc},
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};
use tauri::{AppHandle, Manager};

const TEXT: u8 = 1;
const PNG: u8 = 2;
const JPEG: u8 = 3;
const CHUNK: usize = 256 * 1024;
const RPC_TIMEOUT: Duration = Duration::from_secs(3);
const IMAGE_DUPLICATE_WINDOW: Duration = Duration::from_secs(4);

#[derive(Clone, Copy, Default, Serialize)]
pub(crate) struct ClipboardStatus {
    pub supported: bool,
    pub send: Option<&'static str>,
    pub receive: Option<&'static str>,
}

fn report(app: &AppHandle, client: &Arc<DriveSyncClient>, send: bool, value: &'static str) {
    let state = app.state::<AppState>();
    let mut status = state.clipboard_status.write().unwrap();
    if state.mount_manager.is_current(client) {
        *if send {
            &mut status.send
        } else {
            &mut status.receive
        } = Some(value);
    }
}

struct Clip {
    kind: u8,
    data: Vec<u8>,
}

impl Clip {
    fn hash(&self) -> [u8; 32] {
        let mut sha = Sha256::new();
        sha.update([self.kind]);
        sha.update(&self.data);
        sha.finalize().into()
    }

    fn image_hash(&self) -> Option<[u8; 32]> {
        if !matches!(self.kind, PNG | JPEG) {
            return None;
        }
        let Some(image) = windows::decode_image(self) else {
            return Some(self.hash());
        };
        let mut sha = Sha256::new();
        sha.update(image.width().to_le_bytes());
        sha.update(image.height().to_le_bytes());
        sha.update(image.as_raw());
        Some(sha.finalize().into())
    }
}

#[derive(Default)]
struct RecentImages {
    sent: Option<([u8; 32], Instant)>,
    received: Option<([u8; 32], Instant)>,
}

impl RecentImages {
    fn is_duplicate(&self, image: Option<[u8; 32]>, now: Instant) -> bool {
        image.is_some_and(|image| {
            [self.sent, self.received]
                .into_iter()
                .flatten()
                .any(|(known, time)| {
                    image == known && now.duration_since(time) < IMAGE_DUPLICATE_WINDOW
                })
        })
    }
}

fn limit(kind: u8) -> usize {
    match kind {
        TEXT => 1_000_000,
        PNG | JPEG => 10_000_000,
        _ => 0,
    }
}

pub(crate) fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}

fn allowed(app: &AppHandle, client: &Arc<DriveSyncClient>, send: bool) -> bool {
    let state = app.state::<AppState>();
    if !client.is_connected()
        || !state.mount_manager.is_current(client)
        || state.clipboard_paused_until.load(Ordering::Relaxed) > now_ms()
    {
        return false;
    }
    let config = state.config.read().unwrap();
    if send {
        config.clipboard_send
    } else {
        config.clipboard_receive
    }
}

async fn upload(app: &AppHandle, client: &Arc<DriveSyncClient>, clip: &Clip) -> bool {
    for (index, bytes) in clip.data.chunks(CHUNK).enumerate() {
        if !allowed(app, client, true) {
            return false;
        }
        let mut payload = Vec::with_capacity(10 + bytes.len());
        payload.extend_from_slice(&[1, clip.kind]);
        payload.extend_from_slice(&(clip.data.len() as u32).to_be_bytes());
        payload.extend_from_slice(&((index * CHUNK) as u32).to_be_bytes());
        payload.extend_from_slice(bytes);
        match client
            .request(opcode::CLIPBOARD_SEND, payload, RPC_TIMEOUT)
            .await
        {
            Ok(_) => {}
            Err(crate::protocol::client::ClientError::RemoteStatus(
                crate::protocol::frame::status::ACCESS_DENIED,
                _,
            )) => {
                report(app, client, true, "phone_disabled");
                return false;
            }
            Err(_) => {
                report(app, client, true, "failed");
                return false;
            }
        }
    }
    report(app, client, true, "sent");
    true
}

fn append_chunk(clip: &mut Clip, total: &mut usize, payload: &[u8]) -> Option<()> {
    let (&kind, header) = payload.split_first()?;
    let size = u32::from_be_bytes(header.get(..4)?.try_into().ok()?) as usize;
    let offset = u32::from_be_bytes(header.get(4..8)?.try_into().ok()?) as usize;
    let bytes = header.get(8..)?;
    if size == 0
        || size > limit(kind)
        || bytes.is_empty()
        || bytes.len() > CHUNK
        || offset != clip.data.len()
        || offset + bytes.len() > size
    {
        return None;
    }
    if offset == 0 {
        clip.kind = kind;
        *total = size;
    } else if clip.kind != kind || *total != size {
        return None;
    }
    clip.data.extend_from_slice(bytes);
    Some(())
}

async fn download(app: &AppHandle, client: &Arc<DriveSyncClient>) -> Result<Option<Clip>, ()> {
    let mut clip = Clip {
        kind: 0,
        data: Vec::new(),
    };
    let mut total = 0;
    loop {
        if !allowed(app, client, false) {
            return Ok(None);
        }
        let mut request = vec![2];
        request.extend_from_slice(&(clip.data.len() as u32).to_be_bytes());
        let frame = client
            .request(opcode::CLIPBOARD_SEND, request, RPC_TIMEOUT)
            .await
            .map_err(|_| ())?;
        if frame.payload.is_empty() && clip.data.is_empty() {
            return Ok(None);
        }
        append_chunk(&mut clip, &mut total, &frame.payload).ok_or(())?;
        if clip.data.len() == total {
            return Ok(Some(clip));
        }
    }
}

pub(crate) async fn run(app: AppHandle, client: Arc<DriveSyncClient>) {
    let Some(monitor) = windows::Monitor::start().await else {
        report(&app, &client, true, "windows_failed");
        report(&app, &client, false, "windows_failed");
        return;
    };
    let hwnd = monitor.hwnd;
    let mut tick = tokio::time::interval(Duration::from_millis(550));
    tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    let mut observed = monitor.changes();
    let mut sending = false;
    let mut received = None;
    let mut recent_images = RecentImages::default();
    while client.is_connected() {
        tick.tick().await;
        let change = monitor.changes();
        let send_now = allowed(&app, &client, true);
        if !send_now || !sending {
            observed = change;
            if send_now {
                report(&app, &client, true, "waiting");
            }
        } else if observed != change {
            if let Ok(Some((sequence, value, image))) = tokio::task::spawn_blocking(|| {
                let (sequence, value) = windows::read()?;
                let image = value.as_ref().and_then(Clip::image_hash);
                Some((sequence, value, image))
            })
            .await
            {
                // Rendering a delayed format can itself advance the Windows sequence.
                observed = (sequence, change.1);
                match value {
                    Some(clip)
                        if Some(clip.hash()) != received
                            && !recent_images.is_duplicate(image, Instant::now()) =>
                    {
                        if upload(&app, &client, &clip).await {
                            if let Some(image) = image {
                                recent_images.sent = Some((image, Instant::now()));
                            }
                        }
                    }
                    None if received.is_none() => report(&app, &client, true, "skipped"),
                    _ => {}
                }
            }
        }
        sending = send_now;
        let expected = windows::sequence();
        let clip = match download(&app, &client).await {
            Ok(Some(clip)) => clip,
            Ok(None) => continue,
            Err(()) => {
                report(&app, &client, false, "failed");
                continue;
            }
        };
        let Ok((clip, image)) = tokio::task::spawn_blocking(move || {
            let image = clip.image_hash();
            (clip, image)
        })
        .await
        else {
            continue;
        };
        if recent_images.is_duplicate(image, Instant::now()) {
            continue;
        }
        {
            let apply_app = app.clone();
            let apply_client = client.clone();
            let digest = clip.hash();
            let written = tokio::task::spawn_blocking(move || {
                for _ in 0..4 {
                    if !allowed(&apply_app, &apply_client, false) || windows::sequence() != expected
                    {
                        return None;
                    }
                    if let Some(sequence) = windows::write(hwnd, &clip, expected, || {
                        allowed(&apply_app, &apply_client, false)
                    }) {
                        return Some(sequence);
                    }
                    std::thread::sleep(Duration::from_millis(45));
                }
                None
            })
            .await;
            if let Ok(Some(_)) = written {
                received = Some(digest);
                if let Some(image) = image {
                    recent_images.received = Some((image, Instant::now()));
                }
                report(&app, &client, false, "received");
            } else if allowed(&app, &client, false) {
                report(&app, &client, false, "windows_failed");
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::{codecs::png::PngEncoder, ExtendedColorType, ImageEncoder};

    #[test]
    fn screenshot_reencoded_or_echoed_is_ignored_only_during_the_duplicate_window() {
        fn png(bytes: &[u8], colors: ExtendedColorType) -> Clip {
            let mut data = Vec::new();
            PngEncoder::new(&mut data)
                .write_image(bytes, 1, 1, colors)
                .unwrap();
            Clip { kind: PNG, data }
        }
        let bitmap_render = png(&[71, 31, 7, 255], ExtendedColorType::Rgba8);
        let png_render = png(&[71, 31, 7], ExtendedColorType::Rgb8);
        let different = png(&[71, 31, 8], ExtendedColorType::Rgb8);
        assert_ne!(bitmap_render.hash(), png_render.hash());
        assert_eq!(bitmap_render.image_hash(), png_render.image_hash());

        let now = Instant::now();
        let sent = bitmap_render.image_hash().map(|hash| (hash, now));
        let recent = RecentImages {
            sent,
            received: None,
        };
        assert!(recent.is_duplicate(png_render.image_hash(), now + Duration::from_secs(1)));
        assert!(!recent.is_duplicate(different.image_hash(), now));
        assert!(!recent.is_duplicate(None, now));
        assert!(!recent.is_duplicate(png_render.image_hash(), now + IMAGE_DUPLICATE_WINDOW));
        let received = RecentImages {
            sent: None,
            received: sent,
        };
        assert!(received.is_duplicate(png_render.image_hash(), now));
    }

    #[test]
    fn chunks_must_continue_the_same_item_in_order() {
        let mut clip = Clip {
            kind: 0,
            data: Vec::new(),
        };
        let mut total = 0;
        assert!(
            append_chunk(&mut clip, &mut total, &[TEXT, 0, 0, 0, 3, 0, 0, 0, 0, b'a']).is_some()
        );
        assert!(
            append_chunk(&mut clip, &mut total, &[PNG, 0, 0, 0, 3, 0, 0, 0, 1, b'b']).is_none()
        );
        assert!(
            append_chunk(&mut clip, &mut total, &[TEXT, 0, 0, 0, 3, 0, 0, 0, 2, b'c']).is_none()
        );
        assert!(append_chunk(
            &mut clip,
            &mut total,
            &[TEXT, 0, 0, 0, 3, 0, 0, 0, 1, b'b', b'c']
        )
        .is_some());
        assert_eq!(clip.data, b"abc");
    }
}
