use crate::protocol::client::{ClientError, DriveSyncClient};
use crate::protocol::models::{FileMeta, OpenRequest, TruncateRequest};
use crate::vfs::cache::{parent_wire_path, MetadataCache};
use crate::vfs::name_mapper::decode_segment;
use crate::vfs::readahead::{ReadAheadState, MAX_CHUNK_SIZE};
use crate::vfs::status_map::{client_err_to_ntstatus, filetime_to_unix_ms, unix_ms_to_filetime};
use std::ffi::c_void;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock, RwLock};
use tokio::runtime::Handle;
use windows_sys::Win32::Foundation::{
    LocalFree, STATUS_ACCESS_DENIED, STATUS_MEDIA_WRITE_PROTECTED, STATUS_NOT_A_DIRECTORY,
};
use windows_sys::Win32::Security::Authorization::ConvertStringSecurityDescriptorToSecurityDescriptorW;
use windows_sys::Win32::Security::GetSecurityDescriptorLength;
use windows_sys::Win32::Storage::FileSystem::{
    FILE_ATTRIBUTE_DIRECTORY, FILE_ATTRIBUTE_NORMAL, FILE_ATTRIBUTE_READONLY,
};
use winfsp::filesystem::{
    DirBuffer, DirInfo, DirMarker, FileInfo, FileSecurity, FileSystemContext, OpenFileInfo,
    VolumeInfo, WideNameInfo,
};
use winfsp::{FspError, Result as FspResult, U16CStr};

const FILE_DIRECTORY_FILE: u32 = 0x0000_0001;
const SDDL_REVISION_1: u32 = 1;

static DEFAULT_SD: OnceLock<Vec<u8>> = OnceLock::new();

fn default_security_descriptor() -> &'static [u8] {
    DEFAULT_SD.get_or_init(|| {
        // SDDL granting Everyone (WD) Full Access on local mounted virtual drive.
        let sddl: Vec<u16> = "O:WDG:WDD:(A;;FA;;;WD)\0".encode_utf16().collect();
        let mut sd_ptr: *mut c_void = std::ptr::null_mut();
        let mut sd_len: u32 = 0;
        let ok = unsafe {
            ConvertStringSecurityDescriptorToSecurityDescriptorW(
                sddl.as_ptr(),
                SDDL_REVISION_1,
                &mut sd_ptr,
                &mut sd_len,
            )
        };
        if ok != 0 && !sd_ptr.is_null() {
            let len = if sd_len > 0 {
                sd_len as usize
            } else {
                unsafe { GetSecurityDescriptorLength(sd_ptr) as usize }
            };
            let bytes = unsafe { std::slice::from_raw_parts(sd_ptr as *const u8, len).to_vec() };
            unsafe { LocalFree(sd_ptr) };
            bytes
        } else {
            Vec::new()
        }
    })
}

pub struct DriveFileContext {
    wire_path: RwLock<String>,
    is_dir: bool,
    remote_handle: Mutex<Option<u32>>,
    dir_buffer: DirBuffer,
    readahead: Mutex<ReadAheadState>,
    abort_write: AtomicBool,
    created: bool,
}

pub struct DriveSyncFs {
    client: Arc<DriveSyncClient>,
    rt: Handle,
    cache: Mutex<MetadataCache>,
    volume_label: String,
    read_only: AtomicBool,
}

impl DriveSyncFs {
    pub fn new(
        client: Arc<DriveSyncClient>,
        rt: Handle,
        volume_label: String,
        read_only: bool,
    ) -> Self {
        Self {
            client,
            rt,
            cache: Mutex::new(MetadataCache::new()),
            volume_label,
            read_only: AtomicBool::new(read_only),
        }
    }

    pub fn set_read_only(&self, ro: bool) {
        self.read_only.store(ro, Ordering::Release);
    }

    fn is_read_only(&self) -> bool {
        self.read_only.load(Ordering::Acquire)
    }

    fn require_writable(&self) -> FspResult<()> {
        if self.is_read_only() {
            return Err(FspError::NTSTATUS(STATUS_MEDIA_WRITE_PROTECTED));
        }
        Ok(())
    }

    fn write_error(context: &DriveFileContext, error: ClientError) -> FspError {
        context.abort_write.store(true, Ordering::Release);
        Self::map_err(error)
    }

    fn map_err(e: ClientError) -> FspError {
        FspError::NTSTATUS(client_err_to_ntstatus(&e))
    }

    /// Translate Windows WinFsp path (`\DCIM\Foto~ds2.jpg`) to exact Android wire path (`/DCIM/foto.jpg`).
    fn windows_to_wire(&self, win_path: &U16CStr) -> String {
        let s = win_path.to_string_lossy();
        let trimmed = s.trim_matches('\\');
        if trimmed.is_empty() {
            return "/".to_string();
        }
        let mut wire = String::new();
        let mut cache = self.cache.lock().unwrap();
        for seg in trimmed.split('\\').filter(|p| !p.is_empty()) {
            let parent = if wire.is_empty() { "/" } else { &wire };
            let android_seg = if let Some(dir) = cache.get_dir(parent) {
                dir.name_table.to_android(seg)
            } else {
                decode_segment(seg)
            };
            wire.push('/');
            wire.push_str(&android_seg);
        }
        if wire.is_empty() {
            "/".to_string()
        } else {
            wire
        }
    }

    fn stat_cached(&self, wire_path: &str) -> FspResult<FileMeta> {
        if let Some(meta) = self.cache.lock().unwrap().get_stat(wire_path) {
            return Ok(meta);
        }
        let meta = self
            .rt
            .block_on(self.client.stat(wire_path))
            .map_err(Self::map_err)?;
        self.cache
            .lock()
            .unwrap()
            .put_stat(wire_path.to_string(), meta.clone());
        Ok(meta)
    }

    fn fetch_full_dir(&self, wire_path: &str) -> FspResult<crate::vfs::cache::CachedDir> {
        if let Some(cached) = self.cache.lock().unwrap().get_dir(wire_path) {
            return Ok(cached);
        }
        let mut all_entries = Vec::new();
        let mut cursor = 0usize;
        loop {
            let page = self
                .rt
                .block_on(self.client.readdir(wire_path, cursor, 1000))
                .map_err(Self::map_err)?;
            all_entries.extend(page.entries);
            if !page.has_more {
                break;
            }
            cursor = page.next_cursor;
        }
        let cached = self
            .cache
            .lock()
            .unwrap()
            .put_dir(wire_path.to_string(), all_entries);
        Ok(cached)
    }

    fn fill_file_info(&self, meta: &FileMeta, out: &mut FileInfo) {
        let mut attrs = if meta.is_dir {
            FILE_ATTRIBUTE_DIRECTORY
        } else {
            FILE_ATTRIBUTE_NORMAL
        };
        if meta.readonly || self.is_read_only() {
            attrs |= FILE_ATTRIBUTE_READONLY;
        }
        out.file_attributes = attrs;
        out.reparse_tag = 0;
        out.allocation_size = meta.allocation_size;
        out.file_size = meta.size;
        out.creation_time = unix_ms_to_filetime(meta.ctime_ms);
        out.last_access_time = unix_ms_to_filetime(meta.atime_ms);
        out.last_write_time = unix_ms_to_filetime(meta.mtime_ms);
        out.change_time = out.last_write_time;
        out.index_number = 0;
        out.hard_links = 0;
        out.ea_size = 0;
    }

    fn copy_sd(dest: Option<&mut [c_void]>) -> u64 {
        let sd = default_security_descriptor();
        if let Some(buf) = dest {
            if buf.len() >= sd.len() && !sd.is_empty() {
                unsafe {
                    std::ptr::copy_nonoverlapping(sd.as_ptr(), buf.as_mut_ptr() as *mut u8, sd.len());
                }
            }
        }
        sd.len() as u64
    }
}

impl FileSystemContext for DriveSyncFs {
    type FileContext = DriveFileContext;

    fn get_security_by_name(
        &self,
        file_name: &U16CStr,
        security_descriptor: Option<&mut [c_void]>,
        _reparse_point_resolver: impl FnOnce(&U16CStr) -> Option<FileSecurity>,
    ) -> FspResult<FileSecurity> {
        let wire = self.windows_to_wire(file_name);
        let meta = self.stat_cached(&wire)?;
        let mut attrs = if meta.is_dir {
            FILE_ATTRIBUTE_DIRECTORY
        } else {
            FILE_ATTRIBUTE_NORMAL
        };
        if meta.readonly || self.is_read_only() {
            attrs |= FILE_ATTRIBUTE_READONLY;
        }
        let sz = Self::copy_sd(security_descriptor);
        Ok(FileSecurity {
            reparse: false,
            sz_security_descriptor: sz,
            attributes: attrs,
        })
    }

    fn get_security(
        &self,
        _context: &Self::FileContext,
        security_descriptor: Option<&mut [c_void]>,
    ) -> FspResult<u64> {
        Ok(Self::copy_sd(security_descriptor))
    }

    fn get_volume_info(&self, out_volume_info: &mut VolumeInfo) -> FspResult<()> {
        let fs = self
            .rt
            .block_on(self.client.statfs())
            .map_err(Self::map_err)?;
        out_volume_info.total_size = fs.total_bytes;
        out_volume_info.free_size = fs.available_bytes;
        out_volume_info.set_volume_label(&self.volume_label);
        Ok(())
    }

    fn open(
        &self,
        file_name: &U16CStr,
        _create_options: u32,
        granted_access: u32,
        file_info: &mut OpenFileInfo,
    ) -> FspResult<Self::FileContext> {
        let wire = self.windows_to_wire(file_name);
        let meta = self.stat_cached(&wire)?;
        if meta.is_dir {
            self.fill_file_info(&meta, file_info.as_mut());
            return Ok(DriveFileContext {
                wire_path: RwLock::new(wire),
                is_dir: true,
                remote_handle: Mutex::new(None),
                dir_buffer: DirBuffer::new(),
                readahead: Mutex::new(ReadAheadState::new()),
                abort_write: AtomicBool::new(false),
                created: false,
            });
        }

        // Metadata-only access must not reserve a data writer.
        let wants_write = (granted_access & 0x4000_0006) != 0 && !self.is_read_only();
        let res = self
            .rt
            .block_on(self.client.open(&OpenRequest {
                path: wire.clone(),
                read: true,
                write: wants_write,
                create: false,
                create_new: false,
                truncate: false,
            }))
            .map_err(Self::map_err)?;
        self.fill_file_info(&res.meta, file_info.as_mut());
        Ok(DriveFileContext {
            wire_path: RwLock::new(wire),
            is_dir: false,
            remote_handle: Mutex::new(Some(res.handle_id)),
            dir_buffer: DirBuffer::new(),
            readahead: Mutex::new(ReadAheadState::new()),
            abort_write: AtomicBool::new(false),
            created: false,
        })
    }

    fn create(
        &self,
        file_name: &U16CStr,
        create_options: u32,
        _granted_access: u32,
        _file_attributes: u32,
        _security_descriptor: Option<&[c_void]>,
        _allocation_size: u64,
        _extra_buffer: Option<&[u8]>,
        _extra_buffer_is_reparse_point: bool,
        file_info: &mut OpenFileInfo,
    ) -> FspResult<Self::FileContext> {
        self.require_writable()?;
        let wire = self.windows_to_wire(file_name);
        let is_dir = (create_options & FILE_DIRECTORY_FILE) != 0;

        if is_dir {
            let meta = self
                .rt
                .block_on(self.client.mkdir(&wire))
                .map_err(Self::map_err)?;
            self.cache.lock().unwrap().invalidate_path(&wire);
            self.fill_file_info(&meta, file_info.as_mut());
            return Ok(DriveFileContext {
                wire_path: RwLock::new(wire),
                is_dir: true,
                remote_handle: Mutex::new(None),
                dir_buffer: DirBuffer::new(),
                readahead: Mutex::new(ReadAheadState::new()),
                abort_write: AtomicBool::new(false),
                created: true,
            });
        }

        let res = self
            .rt
            .block_on(self.client.open(&OpenRequest {
                path: wire.clone(),
                read: true,
                write: true,
                create: true,
                create_new: true,
                truncate: false,
            }))
            .map_err(Self::map_err)?;
        self.cache.lock().unwrap().invalidate_path(&wire);
        self.fill_file_info(&res.meta, file_info.as_mut());
        Ok(DriveFileContext {
            wire_path: RwLock::new(wire),
            is_dir: false,
            remote_handle: Mutex::new(Some(res.handle_id)),
            dir_buffer: DirBuffer::new(),
            readahead: Mutex::new(ReadAheadState::new()),
            abort_write: AtomicBool::new(false),
            created: true,
        })
    }

    fn overwrite(
        &self,
        context: &Self::FileContext,
        _file_attributes: u32,
        _replace_file_attributes: bool,
        _allocation_size: u64,
        _extra_buffer: Option<&[u8]>,
        file_info: &mut FileInfo,
    ) -> FspResult<()> {
        self.require_writable()?;
        let handle_id = *context.remote_handle.lock().unwrap();
        let wire = context.wire_path.read().unwrap().clone();
        self.rt
            .block_on(self.client.truncate(&TruncateRequest {
                handle_id,
                path: if handle_id.is_none() { Some(wire.clone()) } else { None },
                new_size: 0,
            }))
            .map_err(|e| Self::write_error(context, e))?;
        context.readahead.lock().unwrap().invalidate();
        self.cache.lock().unwrap().invalidate_path(&wire);
        let meta = self.stat_cached(&wire)?;
        self.fill_file_info(&meta, file_info);
        Ok(())
    }

    fn read(&self, context: &Self::FileContext, buffer: &mut [u8], offset: u64) -> FspResult<u32> {
        let Some(handle_id) = *context.remote_handle.lock().unwrap() else {
            return Err(FspError::NTSTATUS(STATUS_ACCESS_DENIED));
        };
        if buffer.is_empty() {
            return Ok(0);
        }

        // Fast path: serve from sequential read-ahead buffer.
        if let Some(n) = context.readahead.lock().unwrap().try_read(offset, buffer) {
            return Ok(n as u32);
        }

        let fetch_len = context
            .readahead
            .lock()
            .unwrap()
            .next_fetch_len(offset, buffer.len());
        let data = self
            .rt
            .block_on(self.client.read(handle_id, offset, fetch_len as u32))
            .map_err(Self::map_err)?;
        if data.is_empty() {
            return Ok(0);
        }
        let n = data.len().min(buffer.len());
        buffer[..n].copy_from_slice(&data[..n]);
        context.readahead.lock().unwrap().store(offset, data, n);
        Ok(n as u32)
    }

    fn write(
        &self,
        context: &Self::FileContext,
        buffer: &[u8],
        offset: u64,
        write_to_eof: bool,
        _constrained_io: bool,
        file_info: &mut FileInfo,
    ) -> FspResult<u32> {
        self.require_writable()?;
        let Some(handle_id) = *context.remote_handle.lock().unwrap() else {
            return Err(FspError::NTSTATUS(STATUS_ACCESS_DENIED));
        };
        let wire = context.wire_path.read().unwrap().clone();
        let mut cur_offset = if write_to_eof {
            self.stat_cached(&wire)?.size
        } else {
            offset
        };

        let mut total_written = 0u32;
        for chunk in buffer.chunks(MAX_CHUNK_SIZE) {
            let n = self
                .rt
                .block_on(self.client.write(handle_id, cur_offset, chunk))
                .map_err(|e| Self::write_error(context, e))?;
            total_written += n;
            cur_offset += n as u64;
        }
        context.readahead.lock().unwrap().invalidate();
        self.cache.lock().unwrap().invalidate_path(&wire);
        if let Ok(meta) = self.stat_cached(&wire) {
            self.fill_file_info(&meta, file_info);
        }
        Ok(total_written)
    }

    fn flush(&self, context: Option<&Self::FileContext>, file_info: &mut FileInfo) -> FspResult<()> {
        if let Some(ctx) = context {
            if let Some(handle_id) = *ctx.remote_handle.lock().unwrap() {
                self.rt
                    .block_on(self.client.flush(handle_id))
                    .map_err(|e| Self::write_error(ctx, e))?;
            }
            let wire = ctx.wire_path.read().unwrap().clone();
            if let Ok(meta) = self.stat_cached(&wire) {
                self.fill_file_info(&meta, file_info);
            }
        }
        Ok(())
    }

    fn get_file_info(&self, context: &Self::FileContext, file_info: &mut FileInfo) -> FspResult<()> {
        let wire = context.wire_path.read().unwrap().clone();
        let meta = self.stat_cached(&wire)?;
        self.fill_file_info(&meta, file_info);
        Ok(())
    }

    fn set_basic_info(
        &self,
        context: &Self::FileContext,
        _file_attributes: u32,
        _creation_time: u64,
        last_access_time: u64,
        last_write_time: u64,
        _last_change_time: u64,
        file_info: &mut FileInfo,
    ) -> FspResult<()> {
        self.require_writable()?;
        let wire = context.wire_path.read().unwrap().clone();
        let mtime = filetime_to_unix_ms(last_write_time);
        let atime = filetime_to_unix_ms(last_access_time);
        if mtime.is_some() || atime.is_some() {
            self.rt
                .block_on(self.client.set_times(&wire, mtime, atime))
                .map_err(Self::map_err)?;
            self.cache.lock().unwrap().invalidate_path(&wire);
        }
        let meta = self.stat_cached(&wire)?;
        self.fill_file_info(&meta, file_info);
        Ok(())
    }

    fn set_file_size(
        &self,
        context: &Self::FileContext,
        new_size: u64,
        set_allocation_size: bool,
        file_info: &mut FileInfo,
    ) -> FspResult<()> {
        self.require_writable()?;
        let wire = context.wire_path.read().unwrap().clone();
        if !set_allocation_size {
            let handle_id = *context.remote_handle.lock().unwrap();
            self.rt
                .block_on(self.client.truncate(&TruncateRequest {
                    handle_id,
                    path: if handle_id.is_none() { Some(wire.clone()) } else { None },
                    new_size,
                }))
                .map_err(|e| Self::write_error(context, e))?;
            context.readahead.lock().unwrap().invalidate();
            self.cache.lock().unwrap().invalidate_path(&wire);
        }
        let meta = self.stat_cached(&wire)?;
        self.fill_file_info(&meta, file_info);
        Ok(())
    }

    fn rename(
        &self,
        context: &Self::FileContext,
        file_name: &U16CStr,
        new_file_name: &U16CStr,
        replace_if_exists: bool,
    ) -> FspResult<()> {
        self.require_writable()?;
        let from = self.windows_to_wire(file_name);
        let to = self.windows_to_wire(new_file_name);
        self.rt
            .block_on(self.client.rename(&from, &to, replace_if_exists))
            .map_err(Self::map_err)?;
        *context.wire_path.write().unwrap() = to.clone();
        let mut cache = self.cache.lock().unwrap();
        cache.invalidate_path(&from);
        cache.invalidate_path(&to);
        Ok(())
    }

    fn set_delete(
        &self,
        context: &Self::FileContext,
        _file_name: &U16CStr,
        delete_file: bool,
    ) -> FspResult<()> {
        if !delete_file { return Ok(()); }
        self.require_writable()?;
        let wire = context.wire_path.read().unwrap().clone();
        if wire == "/" { return Err(FspError::NTSTATUS(STATUS_ACCESS_DENIED)); }
        let meta = self.rt.block_on(self.client.stat(&wire)).map_err(Self::map_err)?;
        if meta.readonly { return Err(FspError::NTSTATUS(STATUS_ACCESS_DENIED)); }
        if context.is_dir {
            let page = self.rt.block_on(self.client.readdir(&wire, 0, 1)).map_err(Self::map_err)?;
            if !page.entries.is_empty() || page.has_more {
                return Err(FspError::NTSTATUS(windows_sys::Win32::Foundation::STATUS_DIRECTORY_NOT_EMPTY));
            }
        }
        Ok(())
    }

    fn cleanup(&self, context: &Self::FileContext, _file_name: Option<&U16CStr>, flags: u32) {
        // WinFsp reports the final disposition here, including cancelled deletes.
        const FSP_CLEANUP_DELETE: u32 = 1;
        if flags & FSP_CLEANUP_DELETE == 0 { return; }
        let wire = context.wire_path.read().unwrap().clone();
        let result = (|| -> Result<(), ClientError> {
            if let Some(id) = context.remote_handle.lock().unwrap().take() {
                self.rt.block_on(self.client.close(id, true))?;
                // A staged CREATE_NEW has no published file to delete.
                if context.created { return Ok(()); }
            }
            self.rt.block_on(self.client.delete(&wire, false))
        })();
        self.cache.lock().unwrap().invalidate_path(&wire);
        if result.is_err() { self.client.report_fs_error("delete_failed"); }
    }

    fn close(&self, context: Self::FileContext) {
        if let Some(id) = context.remote_handle.lock().unwrap().take() {
            let abort = context.abort_write.load(Ordering::Acquire);
            if self.rt.block_on(self.client.close(id, abort)).is_err() || abort {
                self.client.report_fs_error("save_failed");
            }
            self.cache.lock().unwrap().invalidate_path(&context.wire_path.read().unwrap());
        }
    }

    fn read_directory(
        &self,
        context: &Self::FileContext,
        _pattern: Option<&U16CStr>,
        marker: DirMarker<'_>,
        buffer: &mut [u8],
    ) -> FspResult<u32> {
        if !context.is_dir {
            return Err(FspError::NTSTATUS(STATUS_NOT_A_DIRECTORY));
        }
        let wire = context.wire_path.read().unwrap().clone();
        if let Ok(lock) = context.dir_buffer.acquire(marker.is_none(), None) {
            let dir_meta = self.stat_cached(&wire)?;
            let parent_meta = parent_wire_path(&wire)
                .and_then(|p| self.stat_cached(&p).ok())
                .unwrap_or_else(|| dir_meta.clone());

            let mut dot = DirInfo::<255>::new();
            let _ = dot.set_name(".");
            self.fill_file_info(&dir_meta, dot.file_info_mut());
            let _ = lock.write(&mut dot);

            let mut dotdot = DirInfo::<255>::new();
            let _ = dotdot.set_name("..");
            self.fill_file_info(&parent_meta, dotdot.file_info_mut());
            let _ = lock.write(&mut dotdot);

            let cached = self.fetch_full_dir(&wire)?;
            for entry in &cached.entries {
                let win_name = cached.name_table.to_windows(&entry.name);
                let mut info = DirInfo::<255>::new();
                if info.set_name(&win_name).is_ok() {
                    self.fill_file_info(entry, info.file_info_mut());
                    let _ = lock.write(&mut info);
                }
            }
        }
        Ok(context.dir_buffer.read(marker, buffer))
    }
}
