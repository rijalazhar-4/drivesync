use crate::protocol::models::FileMeta;
use crate::vfs::name_mapper::DirNameTable;
use lru::LruCache;
use std::num::NonZeroUsize;
use std::time::{Duration, Instant};

const STAT_CACHE_CAP: usize = 50_000;
const DIR_CACHE_CAP: usize = 2_048;
const CACHE_TTL: Duration = Duration::from_secs(3);

#[derive(Debug, Clone)]
struct CachedStat {
    meta: FileMeta,
    inserted_at: Instant,
}

#[derive(Debug, Clone)]
pub struct CachedDir {
    pub entries: Vec<FileMeta>,
    pub name_table: DirNameTable,
    inserted_at: Instant,
}

pub struct MetadataCache {
    stats: LruCache<String, CachedStat>,
    dirs: LruCache<String, CachedDir>,
    ttl: Duration,
}

impl MetadataCache {
    pub fn new() -> Self {
        Self::with_ttl(CACHE_TTL)
    }

    pub fn with_ttl(ttl: Duration) -> Self {
        Self {
            stats: LruCache::new(NonZeroUsize::new(STAT_CACHE_CAP).unwrap()),
            dirs: LruCache::new(NonZeroUsize::new(DIR_CACHE_CAP).unwrap()),
            ttl,
        }
    }

    pub fn get_stat(&mut self, wire_path: &str) -> Option<FileMeta> {
        let now = Instant::now();
        if let Some(entry) = self.stats.get(wire_path) {
            if now.duration_since(entry.inserted_at) < self.ttl {
                return Some(entry.meta.clone());
            }
        }
        self.stats.pop(wire_path);
        None
    }

    pub fn put_stat(&mut self, wire_path: String, meta: FileMeta) {
        self.stats.put(
            wire_path,
            CachedStat {
                meta,
                inserted_at: Instant::now(),
            },
        );
    }

    pub fn get_dir(&mut self, wire_path: &str) -> Option<CachedDir> {
        let now = Instant::now();
        if let Some(entry) = self.dirs.get(wire_path) {
            if now.duration_since(entry.inserted_at) < self.ttl {
                return Some(entry.clone());
            }
        }
        self.dirs.pop(wire_path);
        None
    }

    pub fn put_dir(&mut self, wire_path: String, entries: Vec<FileMeta>) -> CachedDir {
        let names: Vec<String> = entries.iter().map(|e| e.name.clone()).collect();
        let name_table = DirNameTable::from_android_names(&names);
        let now = Instant::now();
        let prefix = if wire_path == "/" { "" } else { wire_path.trim_end_matches('/') };
        for meta in &entries {
            let child_path = format!("{prefix}/{}", meta.name);
            self.stats.put(
                child_path,
                CachedStat {
                    meta: meta.clone(),
                    inserted_at: now,
                },
            );
        }
        let cached = CachedDir {
            entries,
            name_table,
            inserted_at: now,
        };
        self.dirs.put(wire_path, cached.clone());
        cached
    }

    pub fn invalidate_path(&mut self, wire_path: &str) {
        self.stats.pop(wire_path);
        self.dirs.pop(wire_path);
        if let Some(parent) = parent_wire_path(wire_path) {
            self.dirs.pop(&parent);
        }
    }

    pub fn clear(&mut self) {
        self.stats.clear();
        self.dirs.clear();
    }
}

pub fn parent_wire_path(wire_path: &str) -> Option<String> {
    if wire_path == "/" {
        return None;
    }
    let trimmed = wire_path.trim_end_matches('/');
    match trimmed.rfind('/') {
        Some(0) => Some("/".to_string()),
        Some(idx) => Some(trimmed[..idx].to_string()),
        None => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn dummy_meta(name: &str, is_dir: bool) -> FileMeta {
        FileMeta {
            name: name.into(),
            size: 123,
            allocation_size: 4096,
            is_dir,
            mtime_ms: 1700000000000,
            ctime_ms: 1700000000000,
            atime_ms: 1700000000000,
            readonly: false,
        }
    }

    #[test]
    fn caches_expires_and_invalidates() {
        let mut cache = MetadataCache::with_ttl(Duration::from_millis(60));
        cache.put_dir("/DCIM".into(), vec![dummy_meta("a.jpg", false)]);
        assert!(cache.get_dir("/DCIM").is_some());
        assert!(cache.get_stat("/DCIM/a.jpg").is_some());

        cache.invalidate_path("/DCIM/a.jpg");
        assert!(cache.get_stat("/DCIM/a.jpg").is_none());
        assert!(cache.get_dir("/DCIM").is_none());

        cache.put_stat("/x.txt".into(), dummy_meta("x.txt", false));
        std::thread::sleep(Duration::from_millis(75));
        assert!(cache.get_stat("/x.txt").is_none());
    }
}
