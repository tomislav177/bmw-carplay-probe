use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Condvar, Mutex};
use std::time::{Duration, Instant};

/// Sample rate emitted by librespot's Symphonia Ogg Vorbis / FLAC / MP3 decoder (44.1 kHz).
pub const SPOTIFY_SAMPLE_RATE: u32 = 44_100;
/// Stereo PCM16-LE (2 channels * 2 bytes = 4 bytes per stereo frame).
pub const BYTES_PER_STEREO_FRAME: usize = 4;
/// Bytes per second at 44.1 kHz stereo S16LE.
pub const BYTES_PER_SECOND: usize = (SPOTIFY_SAMPLE_RATE as usize) * BYTES_PER_STEREO_FRAME;
/// ~400 ms ring buffer capacity (aligned to stereo frame size) — absorbs 5G/Wi-Fi jitter while keeping low latency.
pub const DEFAULT_CAPACITY_BYTES: usize = 70_656;

/// Thread-safe bounded circular PCM buffer connecting `librespot_playback`'s `Sink::write`
/// producer thread directly to Android's `CarPlayAudioSender` (or home preview) consumer thread.
///
/// Backpressure strategy:
/// - When an active consumer is draining PCM (`consumer_active == true` and a read occurred within
///   the last 400 ms), `write_blocking` blocks via `Condvar` until space frees up, naturally
///   locking librespot's playback clock 1:1 to BMW's hardware audio clock with zero drift.
/// - When no consumer is currently draining (e.g. during CarPlay audio stream setup or temporary
///   transition), `write_blocking` paces itself in real time (`bytes / 176_400 s`) and drops the
///   oldest buffered frames if full, so Spotify playback never stalls or explodes in latency.
pub struct PcmRingBuffer {
    buf: Mutex<VecDeque<u8>>,
    space_available: Condvar,
    capacity: usize,
    closed: AtomicBool,
    consumer_active: AtomicBool,
    last_read_epoch_ms: AtomicU64,
    total_written_bytes: AtomicU64,
    total_read_bytes: AtomicU64,
    dropped_bytes: AtomicU64,
    start_instant: Instant,
}

impl PcmRingBuffer {
    pub fn new(capacity_bytes: usize) -> Self {
        let aligned_cap = (capacity_bytes / BYTES_PER_STEREO_FRAME).max(1024) * BYTES_PER_STEREO_FRAME;
        Self {
            buf: Mutex::new(VecDeque::with_capacity(aligned_cap)),
            space_available: Condvar::new(),
            capacity: aligned_cap,
            closed: AtomicBool::new(false),
            consumer_active: AtomicBool::new(false),
            last_read_epoch_ms: AtomicU64::new(0),
            total_written_bytes: AtomicU64::new(0),
            total_read_bytes: AtomicU64::new(0),
            dropped_bytes: AtomicU64::new(0),
            start_instant: Instant::now(),
        }
    }

    fn now_ms(&self) -> u64 {
        self.start_instant.elapsed().as_millis() as u64
    }

    pub fn set_consumer_active(&self, active: bool) {
        self.consumer_active.store(active, Ordering::Release);
        if active {
            self.last_read_epoch_ms.store(self.now_ms(), Ordering::Release);
        }
        self.space_available.notify_all();
    }

    pub fn reopen(&self) {
        self.closed.store(false, Ordering::Release);
    }

    pub fn close(&self) {
        self.closed.store(true, Ordering::Release);
        if let Ok(mut guard) = self.buf.lock() {
            guard.clear();
        }
        self.space_available.notify_all();
    }

    pub fn clear(&self) {
        if let Ok(mut guard) = self.buf.lock() {
            guard.clear();
        }
        self.space_available.notify_all();
    }

    pub fn buffered_bytes(&self) -> usize {
        self.buf.lock().map(|g| g.len()).unwrap_or(0)
    }

    #[allow(dead_code)]
    pub fn stats(&self) -> (u64, u64, u64) {
        (
            self.total_written_bytes.load(Ordering::Relaxed),
            self.total_read_bytes.load(Ordering::Relaxed),
            self.dropped_bytes.load(Ordering::Relaxed),
        )
    }

    fn has_live_consumer(&self) -> bool {
        if !self.consumer_active.load(Ordering::Acquire) {
            return false;
        }
        let last = self.last_read_epoch_ms.load(Ordering::Acquire);
        let now = self.now_ms();
        now.saturating_sub(last) <= 450
    }

    /// Writes `data` (must be stereo S16LE, 4-byte aligned) into the ring buffer with real-time
    /// backpressure. Returns `false` if the ring was closed while waiting.
    pub fn write_blocking(&self, data: &[u8]) -> bool {
        let aligned_len = (data.len() / BYTES_PER_STEREO_FRAME) * BYTES_PER_STEREO_FRAME;
        if aligned_len == 0 {
            return !self.closed.load(Ordering::Acquire);
        }
        let slice = &data[..aligned_len];
        let mut offset = 0usize;

        while offset < slice.len() {
            if self.closed.load(Ordering::Acquire) {
                return false;
            }

            let mut guard = match self.buf.lock() {
                Ok(g) => g,
                Err(poisoned) => poisoned.into_inner(),
            };

            let free = self.capacity.saturating_sub(guard.len());
            if free >= BYTES_PER_STEREO_FRAME {
                let to_copy = ((slice.len() - offset).min(free) / BYTES_PER_STEREO_FRAME)
                    * BYTES_PER_STEREO_FRAME;
                guard.extend(&slice[offset..offset + to_copy]);
                offset += to_copy;
                self.total_written_bytes.fetch_add(to_copy as u64, Ordering::Relaxed);
                continue;
            }

            if self.has_live_consumer() {
                // Active CarPlay/preview consumer: wait for it to drain space
                let (new_guard, _timeout) = match self
                    .space_available
                    .wait_timeout(guard, Duration::from_millis(25))
                {
                    Ok(res) => res,
                    Err(poisoned) => poisoned.into_inner(),
                };
                drop(new_guard);
            } else {
                // No consumer currently draining: pace in real time and keep newest audio frames
                let remaining = slice.len() - offset;
                let chunk = remaining.min(self.capacity);
                let drop_needed = (guard.len() + chunk).saturating_sub(self.capacity);
                let aligned_drop =
                    ((drop_needed + BYTES_PER_STEREO_FRAME - 1) / BYTES_PER_STEREO_FRAME)
                        * BYTES_PER_STEREO_FRAME;
                let actual_drop = aligned_drop.min(guard.len());
                if actual_drop > 0 {
                    guard.drain(..actual_drop);
                    self.dropped_bytes.fetch_add(actual_drop as u64, Ordering::Relaxed);
                }
                guard.extend(&slice[offset..offset + chunk]);
                offset += chunk;
                self.total_written_bytes.fetch_add(chunk as u64, Ordering::Relaxed);
                drop(guard);

                let pace_us = ((chunk as u64) * 1_000_000) / (BYTES_PER_SECOND as u64);
                if pace_us > 0 {
                    // Sleep in small increments so shutdown/consumer attach wakes us quickly
                    let sleep_ms = (pace_us / 1000).clamp(1, 30);
                    std::thread::sleep(Duration::from_millis(sleep_ms));
                }
            }
        }
        true
    }

    /// Non-blocking read of up to `out.len()` bytes (rounded down to 4-byte stereo frame boundary).
    pub fn read_available(&self, out: &mut [u8]) -> usize {
        self.last_read_epoch_ms.store(self.now_ms(), Ordering::Release);
        let max_aligned = (out.len() / BYTES_PER_STEREO_FRAME) * BYTES_PER_STEREO_FRAME;
        if max_aligned == 0 {
            return 0;
        }

        let read_count = {
            let mut guard = match self.buf.lock() {
                Ok(g) => g,
                Err(poisoned) => poisoned.into_inner(),
            };
            let avail = (guard.len() / BYTES_PER_STEREO_FRAME) * BYTES_PER_STEREO_FRAME;
            let to_read = avail.min(max_aligned);
            if to_read > 0 {
                let (front, back) = guard.as_slices();
                let first = to_read.min(front.len());
                out[..first].copy_from_slice(&front[..first]);
                if first < to_read {
                    let second = to_read - first;
                    out[first..to_read].copy_from_slice(&back[..second]);
                }
                guard.drain(..to_read);
            }
            to_read
        };

        if read_count > 0 {
            self.total_read_bytes.fetch_add(read_count as u64, Ordering::Relaxed);
            self.space_available.notify_one();
        }
        read_count
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;

    #[test]
    fn write_and_read_preserves_stereo_alignment_and_order() {
        let ring = PcmRingBuffer::new(4096);
        ring.set_consumer_active(true);

        let payload: Vec<u8> = (0u8..=255u8).cycle().take(1024).collect();
        assert!(ring.write_blocking(&payload));
        assert_eq!(ring.buffered_bytes(), 1024);

        let mut out = vec![0u8; 515]; // intentionally unaligned by 3 bytes
        let n1 = ring.read_available(&mut out);
        assert_eq!(n1, 512);
        assert_eq!(&out[..512], &payload[..512]);

        let mut out2 = vec![0u8; 1024];
        let n2 = ring.read_available(&mut out2);
        assert_eq!(n2, 512);
        assert_eq!(&out2[..512], &payload[512..1024]);
        assert_eq!(ring.buffered_bytes(), 0);
    }

    #[test]
    fn blocking_producer_unblocks_when_consumer_drains() {
        let ring = Arc::new(PcmRingBuffer::new(4096));
        ring.set_consumer_active(true);

        let ring_prod = Arc::clone(&ring);
        let producer = std::thread::spawn(move || {
            let chunk = vec![0x5Au8; 8192];
            ring_prod.write_blocking(&chunk)
        });

        let mut total = 0usize;
        let mut scratch = vec![0u8; 1024];
        let deadline = Instant::now() + Duration::from_secs(2);
        while total < 8192 && Instant::now() < deadline {
            let n = ring.read_available(&mut scratch);
            total += n;
            if n == 0 {
                std::thread::sleep(Duration::from_millis(5));
            }
        }

        assert!(producer.join().unwrap());
        assert_eq!(total, 8192);
    }

    #[test]
    fn close_unblocks_waiting_producer() {
        let ring = Arc::new(PcmRingBuffer::new(4096));
        ring.set_consumer_active(true);

        let ring_prod = Arc::clone(&ring);
        let producer = std::thread::spawn(move || {
            let chunk = vec![0x11u8; 16384];
            ring_prod.write_blocking(&chunk)
        });

        std::thread::sleep(Duration::from_millis(30));
        ring.close();
        assert!(!producer.join().unwrap());
    }
}
