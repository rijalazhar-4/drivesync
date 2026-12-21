use super::{Clip, JPEG, PNG, TEXT};
use image::{ImageEncoder, ImageReader};
use std::sync::{
    atomic::{AtomicU64, Ordering},
    mpsc, Arc,
};
use std::time::Duration;
use std::{ffi::c_void, io::Cursor, mem, ptr, slice};
use windows_sys::Win32::{
    Foundation::{GlobalFree, HANDLE, HWND},
    Graphics::Gdi::{
        GetDC, GetDIBits, GetObjectW, ReleaseDC, BITMAP, BITMAPINFO, BITMAPINFOHEADER, BI_RGB,
        DIB_RGB_COLORS,
    },
    System::{
        DataExchange::*,
        Memory::{GlobalAlloc, GlobalLock, GlobalSize, GlobalUnlock, GMEM_MOVEABLE},
    },
    UI::WindowsAndMessaging::{
        CreateWindowExW, DestroyWindow, DispatchMessageW, PeekMessageW, HWND_MESSAGE, MSG,
        PM_REMOVE, WM_CLIPBOARDUPDATE,
    },
};

const CF_BITMAP: u32 = 2;
const CF_DIB: u32 = 8;
const CF_UNICODETEXT: u32 = 13;
const MAX_PIXELS: u32 = 20_000_000;
const RECEIVED_FORMAT: &str = "DriveSync.ReceivedClipboard";
const HISTORY_FORMAT: &str = "CanIncludeInClipboardHistory";
const CLOUD_FORMAT: &str = "CanUploadToCloudClipboard";

pub(super) fn sequence() -> u32 {
    unsafe { GetClipboardSequenceNumber() }
}

pub(super) struct Monitor {
    pub hwnd: usize,
    changes: Arc<AtomicU64>,
    _stop: mpsc::Sender<()>,
}

impl Monitor {
    pub async fn start() -> Option<Self> {
        let (stop, stopped) = mpsc::channel();
        let (ready, window) = tokio::sync::oneshot::channel();
        let changes = Arc::new(AtomicU64::new(0));
        let notifications = changes.clone();
        std::thread::Builder::new()
            .name("drivesync-clipboard".into())
            .spawn(move || {
                let class: Vec<u16> = "STATIC".encode_utf16().chain(Some(0)).collect();
                let hwnd = unsafe {
                    CreateWindowExW(
                        0,
                        class.as_ptr(),
                        ptr::null(),
                        0,
                        0,
                        0,
                        0,
                        0,
                        HWND_MESSAGE,
                        ptr::null_mut(),
                        ptr::null_mut(),
                        ptr::null(),
                    )
                };
                if hwnd.is_null() {
                    return;
                }
                let listening = unsafe { AddClipboardFormatListener(hwnd) } != 0;
                if ready.send(hwnd as usize).is_ok() {
                    loop {
                        let mut message: MSG = unsafe { mem::zeroed() };
                        for _ in 0..64 {
                            if unsafe { PeekMessageW(&mut message, hwnd, 0, 0, PM_REMOVE) } == 0 {
                                break;
                            }
                            if message.message == WM_CLIPBOARDUPDATE {
                                notifications.fetch_add(1, Ordering::Relaxed);
                            } else {
                                unsafe {
                                    DispatchMessageW(&message);
                                }
                            }
                        }
                        if !matches!(
                            stopped.recv_timeout(Duration::from_millis(35)),
                            Err(mpsc::RecvTimeoutError::Timeout)
                        ) {
                            break;
                        }
                    }
                }
                unsafe {
                    if listening {
                        RemoveClipboardFormatListener(hwnd);
                    }
                    DestroyWindow(hwnd);
                }
            })
            .ok()?;
        let hwnd = window.await.ok()?;
        Some(Self {
            hwnd,
            changes,
            _stop: stop,
        })
    }

    pub fn changes(&self) -> (u32, u64) {
        (sequence(), self.changes.load(Ordering::Relaxed))
    }
}

struct Clipboard;

impl Clipboard {
    fn open(hwnd: HWND) -> Option<Self> {
        (unsafe { OpenClipboard(hwnd) } != 0).then(|| Self)
    }
}

impl Drop for Clipboard {
    fn drop(&mut self) {
        unsafe {
            CloseClipboard();
        }
    }
}

fn format(name: &str) -> u32 {
    let value: Vec<u16> = name.encode_utf16().chain(Some(0)).collect();
    unsafe { RegisterClipboardFormatW(value.as_ptr()) }
}

fn bytes(kind: u32, max: usize) -> Option<Vec<u8>> {
    let handle = unsafe { GetClipboardData(kind) };
    let size = unsafe { GlobalSize(handle) };
    if size == 0 || size > max {
        return None;
    }
    let address = unsafe { GlobalLock(handle) };
    if address.is_null() {
        return None;
    }
    let data = unsafe { slice::from_raw_parts(address.cast::<u8>(), size).to_vec() };
    unsafe {
        GlobalUnlock(handle);
    }
    Some(data)
}

pub(super) fn read() -> Option<(u32, Option<Clip>)> {
    let _guard = Clipboard::open(ptr::null_mut())?;
    let clip = read_contents();
    Some((sequence(), clip))
}

fn read_contents() -> Option<Clip> {
    let history = format(HISTORY_FORMAT);
    if unsafe { IsClipboardFormatAvailable(format(RECEIVED_FORMAT)) } != 0
        || unsafe {
            IsClipboardFormatAvailable(format("ExcludeClipboardContentFromMonitorProcessing"))
        } != 0
        || (unsafe { IsClipboardFormatAvailable(history) } != 0
            && bytes(history, 16).is_none_or(|value| value.get(..4) != Some(&[1, 0, 0, 0])))
    {
        return None;
    }
    if let Some(png) = bytes(format("PNG"), super::limit(PNG)) {
        if png.starts_with(b"\x89PNG\r\n\x1a\n") {
            return Some(Clip {
                kind: PNG,
                data: png,
            });
        }
    }
    if let Some(bitmap) = bitmap() {
        return encode_png(bitmap.0, bitmap.1, &bitmap.2)
            .filter(|data| data.len() <= super::limit(PNG))
            .map(|data| Clip { kind: PNG, data });
    }
    bytes(CF_UNICODETEXT, super::limit(TEXT) * 2 + 2).and_then(|raw| {
        let wide: Vec<u16> = raw
            .chunks_exact(2)
            .map(|pair| u16::from_le_bytes([pair[0], pair[1]]))
            .take_while(|unit| *unit != 0)
            .collect();
        let text = String::from_utf16(&wide).ok()?.into_bytes();
        (!text.is_empty() && text.len() <= super::limit(TEXT)).then_some(Clip {
            kind: TEXT,
            data: text,
        })
    })
}

fn bitmap() -> Option<(u32, u32, Vec<u8>)> {
    let handle = unsafe { GetClipboardData(CF_BITMAP) };
    if handle.is_null() {
        return None;
    }
    let mut info: BITMAP = unsafe { mem::zeroed() };
    if unsafe {
        GetObjectW(
            handle,
            mem::size_of::<BITMAP>() as i32,
            (&mut info as *mut BITMAP).cast(),
        )
    } == 0
    {
        return None;
    }
    let width = u32::try_from(info.bmWidth).ok()?;
    let height = u32::try_from(info.bmHeight).ok()?;
    let count = pixels(width, height)?;
    let mut target: BITMAPINFO = unsafe { mem::zeroed() };
    target.bmiHeader = header(width, height);
    let mut rgba = vec![0; count * 4];
    let dc = unsafe { GetDC(ptr::null_mut()) };
    if dc.is_null() {
        return None;
    }
    let lines = unsafe {
        GetDIBits(
            dc,
            handle,
            0,
            height,
            rgba.as_mut_ptr().cast(),
            &mut target,
            DIB_RGB_COLORS,
        )
    };
    unsafe {
        ReleaseDC(ptr::null_mut(), dc);
    }
    if lines != height as i32 {
        return None;
    }
    for pixel in rgba.chunks_exact_mut(4) {
        pixel.swap(0, 2);
        pixel[3] = 255;
    }
    Some((width, height, rgba))
}

fn pixels(width: u32, height: u32) -> Option<usize> {
    let count = width.checked_mul(height)?;
    (count > 0 && count <= MAX_PIXELS).then_some(count as usize)
}

fn header(width: u32, height: u32) -> BITMAPINFOHEADER {
    BITMAPINFOHEADER {
        biSize: mem::size_of::<BITMAPINFOHEADER>() as u32,
        biWidth: width as i32,
        biHeight: -(height as i32),
        biPlanes: 1,
        biBitCount: 32,
        biCompression: BI_RGB,
        biSizeImage: width * height * 4,
        ..unsafe { mem::zeroed() }
    }
}

fn encode_png(width: u32, height: u32, rgba: &[u8]) -> Option<Vec<u8>> {
    let mut output = Vec::new();
    image::codecs::png::PngEncoder::new(&mut output)
        .write_image(rgba, width, height, image::ExtendedColorType::Rgba8)
        .ok()?;
    Some(output)
}

pub(super) fn decode_image(clip: &Clip) -> Option<image::RgbaImage> {
    let kind = match clip.kind {
        PNG => image::ImageFormat::Png,
        JPEG => image::ImageFormat::Jpeg,
        _ => return None,
    };
    let mut reader = ImageReader::with_format(Cursor::new(&clip.data), kind);
    let mut limits = image::Limits::default();
    limits.max_image_width = Some(8192);
    limits.max_image_height = Some(8192);
    limits.max_alloc = Some(128_000_000);
    reader.limits(limits);
    let decoder = reader.into_decoder().ok()?;
    let (width, height) = image::ImageDecoder::dimensions(&decoder);
    pixels(width, height)?;
    Some(
        image::DynamicImage::from_decoder(decoder)
            .ok()?
            .into_rgba8(),
    )
}

struct ClipboardMemory(HANDLE);

impl ClipboardMemory {
    fn new(bytes: &[u8]) -> Option<Self> {
        let handle = unsafe { GlobalAlloc(GMEM_MOVEABLE, bytes.len()) };
        if handle.is_null() {
            return None;
        }
        let block = Self(handle);
        let buffer = unsafe { GlobalLock(handle) };
        if buffer.is_null() {
            return None;
        }
        unsafe {
            ptr::copy_nonoverlapping(bytes.as_ptr(), buffer.cast::<u8>(), bytes.len());
            GlobalUnlock(handle);
        }
        Some(block)
    }

    fn publish(mut self, format: u32) -> bool {
        if format == 0 || unsafe { SetClipboardData(format, self.0) }.is_null() {
            return false;
        }
        self.0 = ptr::null_mut();
        true
    }
}

impl Drop for ClipboardMemory {
    fn drop(&mut self) {
        if !self.0.is_null() {
            unsafe {
                GlobalFree(self.0);
            }
        }
    }
}

pub(super) fn write(
    hwnd: usize,
    clip: &Clip,
    expected: u32,
    can_write: impl FnOnce() -> bool,
) -> Option<u32> {
    let contents = match clip.kind {
        TEXT => {
            let text = std::str::from_utf8(&clip.data).ok()?;
            if text.contains('\0') {
                return None;
            }
            let wide: Vec<u8> = text
                .encode_utf16()
                .chain(Some(0))
                .flat_map(u16::to_le_bytes)
                .collect();
            vec![(CF_UNICODETEXT, ClipboardMemory::new(&wide)?)]
        }
        PNG | JPEG => {
            let decoded = decode_image(clip)?;
            let (width, height) = decoded.dimensions();
            let mut rgba = decoded.into_raw();
            let output = if clip.kind == PNG {
                clip.data.clone()
            } else {
                encode_png(width, height, &rgba)?
            };
            let dib_header = header(width, height);
            let mut dib = unsafe {
                slice::from_raw_parts(
                    (&dib_header as *const BITMAPINFOHEADER).cast::<u8>(),
                    mem::size_of::<BITMAPINFOHEADER>(),
                )
            }
            .to_vec();
            for pixel in rgba.chunks_exact_mut(4) {
                pixel.swap(0, 2);
            }
            dib.extend_from_slice(&rgba);
            vec![
                (CF_DIB, ClipboardMemory::new(&dib)?),
                (format("PNG"), ClipboardMemory::new(&output)?),
            ]
        }
        _ => return None,
    };

    // DriveSync's marker suppresses echo without excluding the item from Windows history.
    let metadata = [
        (
            format(CLOUD_FORMAT),
            ClipboardMemory::new(&0_u32.to_le_bytes())?,
        ),
        (format(RECEIVED_FORMAT), ClipboardMemory::new(&[1])?),
        (
            format(HISTORY_FORMAT),
            ClipboardMemory::new(&1_u32.to_le_bytes())?,
        ),
    ];
    if metadata.iter().any(|(format, _)| *format == 0) {
        return None;
    }
    let guard = Clipboard::open(hwnd as *mut c_void)?;
    if !can_write() || sequence() != expected || unsafe { EmptyClipboard() } == 0 {
        return None;
    }
    for (format, data) in metadata {
        if !data.publish(format) {
            return None;
        }
    }
    let mut success = false;
    for (kind, data) in contents {
        success |= data.publish(kind);
    }
    let written = sequence();
    drop(guard);
    success.then_some(written)
}
