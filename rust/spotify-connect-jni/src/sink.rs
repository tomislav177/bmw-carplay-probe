use std::sync::Arc;

use librespot_playback::audio_backend::{Sink, SinkError, SinkResult};
use librespot_playback::convert::Converter;
use librespot_playback::decoder::AudioPacket;

use crate::pcm_ring::PcmRingBuffer;

/// Custom `librespot_playback::audio_backend::Sink` that converts decoded Spotify audio
/// into stereo 44.1 kHz S16LE PCM frames and feeds them straight into [PcmRingBuffer]
/// for BMW CarPlay RTP streaming (zero local speaker / Rodio / AAudo dependency).
pub struct CarPlayPcmSink {
    ring: Arc<PcmRingBuffer>,
    scratch_bytes: Vec<u8>,
}

impl CarPlayPcmSink {
    pub fn new(ring: Arc<PcmRingBuffer>) -> Self {
        Self {
            ring,
            scratch_bytes: Vec::with_capacity(16_384),
        }
    }
}

impl Sink for CarPlayPcmSink {
    fn start(&mut self) -> SinkResult<()> {
        self.ring.reopen();
        Ok(())
    }

    fn stop(&mut self) -> SinkResult<()> {
        self.ring.clear();
        Ok(())
    }

    fn write(&mut self, packet: AudioPacket, converter: &mut Converter) -> SinkResult<()> {
        match packet {
            AudioPacket::Samples(samples) => {
                let s16 = converter.f64_to_s16(&samples);
                self.scratch_bytes.clear();
                self.scratch_bytes.reserve(s16.len() * 2);
                for sample in s16.iter() {
                    self.scratch_bytes.extend_from_slice(&sample.to_le_bytes());
                }
                if !self.ring.write_blocking(&self.scratch_bytes) {
                    return Err(SinkError::NotConnected(
                        "CarPlay PCM sink closed".to_string(),
                    ));
                }
                Ok(())
            }
            AudioPacket::Raw(raw) => {
                if !self.ring.write_blocking(&raw) {
                    return Err(SinkError::NotConnected(
                        "CarPlay PCM sink closed".to_string(),
                    ));
                }
                Ok(())
            }
        }
    }
}
