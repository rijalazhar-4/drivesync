pub const BASE_CHUNK_SIZE: usize = 256 * 1024; // 256 KiB
pub const MAX_CHUNK_SIZE: usize = 1024 * 1024; // 1 MiB
pub const MAX_READAHEAD_SIZE: usize = 2 * 1024 * 1024; // 2 MiB

#[derive(Debug, Default)]
pub struct ReadAheadState {
    buf_offset: u64,
    buf: Vec<u8>,
    last_end_offset: u64,
    sequential_hits: u32,
}

impl ReadAheadState {
    pub fn new() -> Self {
        Self::default()
    }

    /// Try serving `[offset .. offset + max_len]` from cached read-ahead buffer.
    pub fn try_read(&mut self, offset: u64, dest: &mut [u8]) -> Option<usize> {
        let buf_end = self.buf_offset.saturating_add(self.buf.len() as u64);
        if offset >= self.buf_offset && offset < buf_end {
            let start = (offset - self.buf_offset) as usize;
            let avail = self.buf.len() - start;
            // A short cached prefix is not EOF. Fetch the full range on a boundary miss.
            if avail < dest.len() {
                return None;
            }
            let n = dest.len();
            dest[..n].copy_from_slice(&self.buf[start..start + n]);
            self.record_seq(offset, n);
            return Some(n);
        }
        None
    }

    /// Compute optimal fetch length for a cache miss at `offset`.
    pub fn next_fetch_len(&mut self, offset: u64, requested: usize) -> usize {
        if offset == self.last_end_offset && self.last_end_offset > 0 {
            self.sequential_hits = self.sequential_hits.saturating_add(1);
        } else {
            self.sequential_hits = 0;
            self.buf.clear();
        }
        let target = if self.sequential_hits >= 2 {
            MAX_READAHEAD_SIZE
        } else if self.sequential_hits >= 1 {
            MAX_CHUNK_SIZE
        } else {
            BASE_CHUNK_SIZE
        };
        requested.max(target).min(MAX_READAHEAD_SIZE)
    }

    pub fn store(&mut self, offset: u64, data: Vec<u8>, served_len: usize) {
        self.buf_offset = offset;
        self.buf = data;
        self.last_end_offset = offset.saturating_add(served_len as u64);
    }

    pub fn invalidate(&mut self) {
        self.buf.clear();
        self.buf_offset = 0;
        self.sequential_hits = 0;
    }

    fn record_seq(&mut self, offset: u64, n: usize) {
        if offset == self.last_end_offset {
            self.sequential_hits = self.sequential_hits.saturating_add(1);
        }
        self.last_end_offset = offset.saturating_add(n as u64);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn crossing_cache_boundary_never_returns_false_eof() {
        let mut ra = ReadAheadState::new();
        ra.store(0, vec![1; 10], 8);
        assert_eq!(ra.try_read(8, &mut [0; 4]), None);
    }

    #[test]
    fn adaptive_chunking_and_random_seek_reset() {
        let mut ra = ReadAheadState::new();
        assert_eq!(ra.next_fetch_len(0, 4096), BASE_CHUNK_SIZE);
        ra.store(0, vec![7u8; BASE_CHUNK_SIZE], 4096);

        let mut out = [0u8; 4096];
        assert_eq!(ra.try_read(4096, &mut out), Some(4096));
        assert_eq!(out[0], 7);

        // Sequential miss escalates to MAX_CHUNK_SIZE or MAX_READAHEAD_SIZE
        let next = ra.next_fetch_len(8192, 4096);
        assert!(next >= MAX_CHUNK_SIZE);

        // Random seek resets back to BASE_CHUNK_SIZE
        assert_eq!(ra.next_fetch_len(10_000_000, 4096), BASE_CHUNK_SIZE);
    }
}
