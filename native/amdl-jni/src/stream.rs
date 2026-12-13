// SPDX-License-Identifier: GPL-3.0-only
// AM++ addition (not present in upstream AMDL).
//
// Decrypts an asset while it is received and hands out every sample as soon as its
// bytes are in, whatever the size of the fragments: the sample table of a fragment
// (`moof`) precedes its data (`mdat`), so each sample is located before it arrives.
// The boxes are read with the upstream helpers and every sample goes through the
// upstream `decrypt_sample_in_place`, so a stream decrypts exactly as
// `decrypt_track_samples` decrypts the whole asset.

use std::io;

use aes::Aes128;
use aes::cipher::KeyInit;

use crate::decrypt::{
    be_u32, be_u64, decrypt_sample_in_place, extract_encryption_info_per_stsd, extract_track_id,
    extract_trex_defaults, fourcc, parse_moof_mdat, EncryptionInfo, Sample,
    DEFAULT_SONG_DECRYPTION_KEY,
};

/// Bytes ahead of the next sample still to be decrypted are dropped in one go.
const COMPACT_ABOVE: u64 = 64 * 1024;

fn invalid(message: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}

/// A `moof` and the `mdat` it describes, while that data is still arriving.
struct Fragment {
    samples: Vec<Sample>,
    subsamples: Vec<(usize, usize)>,
    /// Samples decrypted so far.
    next: usize,
    /// Offset in the asset just past the `mdat`.
    end: u64,
}

/// One asset, fed in asset order by its receiver. Not thread safe.
pub struct TrackStream {
    song_aes: Aes128,
    track_aes: Aes128,

    // Read from the `moov`.
    track_id: u32,
    default_duration: u32,
    default_size: usize,
    encryption_info: Vec<Option<EncryptionInfo>>,
    default_encryption: EncryptionInfo,
    have_moov: bool,

    /// Bytes from `stream_offset` on: the box being read, or the fragment being decrypted.
    pending: Vec<u8>,
    stream_offset: u64,
    /// A complete `moof` at the head of `pending` (its size) that waits for its `mdat`.
    waiting_moof: Option<usize>,
    fragment: Option<Fragment>,
    /// The input ended, so a box that runs to the end of the asset has a size now.
    at_end: bool,

    /// Samples decrypted and not taken yet, and their byte sizes.
    output: Vec<u8>,
    sizes: Vec<u32>,
    scratch: Vec<u8>,
}

impl TrackStream {
    pub fn new(key: &[u8; 16]) -> Self {
        Self {
            song_aes: Aes128::new(&DEFAULT_SONG_DECRYPTION_KEY.into()),
            track_aes: Aes128::new(&(*key).into()),
            track_id: 0,
            default_duration: 1024,
            default_size: 0,
            encryption_info: Vec::new(),
            default_encryption: EncryptionInfo::default(),
            have_moov: false,
            pending: Vec::new(),
            stream_offset: 0,
            waiting_moof: None,
            fragment: None,
            at_end: false,
            output: Vec::new(),
            sizes: Vec::new(),
            scratch: Vec::new(),
        }
    }

    /// Appends the next encrypted bytes and returns how many samples became available.
    pub fn feed(&mut self, data: &[u8]) -> io::Result<usize> {
        if self.at_end {
            return Err(invalid("decrypt: data after the end of the asset"));
        }
        let before = self.sizes.len();
        self.pending.extend_from_slice(data);
        self.pump()?;
        Ok(self.sizes.len() - before)
    }

    /// The last byte was fed. Fails when the asset ends inside a box or a fragment.
    pub fn finish(&mut self) -> io::Result<()> {
        if self.at_end {
            return Ok(());
        }
        self.at_end = true;
        self.pump()?;
        if self.fragment.is_some() || self.waiting_moof.is_some() || self.pending.len() >= 8 {
            return Err(invalid("decrypt: invalid top-level MP4 box layout"));
        }
        Ok(())
    }

    /// The bytes of the samples decrypted since the last call.
    pub fn take_output(&mut self) -> Vec<u8> {
        std::mem::take(&mut self.output)
    }

    /// The byte sizes of those samples, in order.
    pub fn take_sizes(&mut self) -> Vec<u32> {
        std::mem::take(&mut self.sizes)
    }

    /// Reads what it can of the buffered input: whole boxes, and the samples of the
    /// current fragment whose bytes are all in. Returns as soon as it needs more.
    fn pump(&mut self) -> io::Result<()> {
        loop {
            if let Some(fragment) = &self.fragment {
                let end = fragment.end;
                self.decrypt_arrived()?;
                if self.stream_offset + (self.pending.len() as u64) < end {
                    self.compact();
                    return Ok(());
                }
                self.step_over(end - self.stream_offset);
                self.fragment = None;
                continue;
            }
            if self.waiting_moof.is_some() {
                if !self.bind_mdat()? {
                    return Ok(());
                }
                continue;
            }
            let Some((typ, size, _header)) = self.peek_box(0) else {
                return Ok(());
            };
            if !self.covers(0, size) {
                return Ok(());
            }
            if &typ == b"moov" {
                let moov = self.pending[..size].to_vec();
                self.read_moov(&moov)?;
                self.step_over(size as u64);
            } else if &typ == b"moof" {
                if !self.have_moov {
                    return Err(invalid("decrypt: moov box not found"));
                }
                self.waiting_moof = Some(size);
            } else {
                // Data without a sample table, as in an init segment, and every other box.
                self.step_over(size as u64);
            }
        }
    }

    /// Binds the complete `moof` at the head of the buffer to the `mdat` that follows
    /// it. False while that `mdat`'s header is still arriving.
    fn bind_mdat(&mut self) -> io::Result<bool> {
        let mut moof_size = self.waiting_moof.unwrap_or(0);
        let mut at = moof_size;
        loop {
            let Some((typ, size, header)) = self.peek_box(at) else {
                return Ok(false);
            };
            if &typ == b"mdat" {
                // Its header locates every sample of the fragment; the data itself is
                // decrypted as it arrives.
                let moof = self.pending[..moof_size].to_vec();
                let data_offset = self.stream_offset + at as u64 + header as u64;
                let mut samples = Vec::new();
                let mut subsamples = Vec::new();
                parse_moof_mdat(
                    usize::MAX,
                    &moof,
                    self.default_duration,
                    self.default_size,
                    self.track_id,
                    self.stream_offset as usize,
                    data_offset as usize,
                    &self.encryption_info,
                    self.default_encryption,
                    size - header,
                    &mut samples,
                    &mut subsamples,
                );
                self.waiting_moof = None;
                self.fragment = Some(Fragment {
                    samples,
                    subsamples,
                    next: 0,
                    end: self.stream_offset + at as u64 + size as u64,
                });
                return Ok(true);
            }
            // A box in between is stepped over once it is whole.
            if !self.covers(at, size) {
                return Ok(false);
            }
            if &typ == b"moof" {
                // Upstream pairs an `mdat` with the latest `moof` before it.
                self.step_over(at as u64);
                moof_size = size;
                at = size;
            } else {
                at += size;
            }
        }
    }

    /// Takes the track and protection parameters from the init segment, as `extract_song` does.
    fn read_moov(&mut self, moov: &[u8]) -> io::Result<()> {
        self.track_id = extract_track_id(moov, b"soun", 0);
        if self.track_id == 0 {
            return Err(invalid("decrypt: audio track not found"));
        }
        let (duration, size) = extract_trex_defaults(moov, self.track_id);
        self.default_duration = duration;
        self.default_size = size;
        self.encryption_info = extract_encryption_info_per_stsd(moov);
        self.default_encryption = self
            .encryption_info
            .iter()
            .flatten()
            .copied()
            .next()
            .unwrap_or_default();
        self.have_moov = true;
        Ok(())
    }

    /// The top-level box that starts at [at]: its type, size and header size. None
    /// while its header is still arriving, or while it is invalid. A box that runs to
    /// the end of the asset has no size before [Self::finish].
    fn peek_box(&self, at: usize) -> Option<([u8; 4], usize, usize)> {
        let data = self.pending.as_slice();
        if at.checked_add(8).filter(|end| *end <= data.len()).is_none() {
            return None;
        }
        let raw_size = be_u32(data, at)?;
        let typ = fourcc(data.get(at + 4..at + 8)?);
        let mut header = 8;
        let size = if raw_size == 1 {
            if at.checked_add(16).filter(|end| *end <= data.len()).is_none() {
                return None;
            }
            header = 16;
            usize::try_from(be_u64(data, at + 8)?).ok()?
        } else if raw_size == 0 {
            if !self.at_end {
                return None;
            }
            data.len() - at
        } else {
            raw_size as usize
        };
        if size < header {
            return None;
        }
        Some((typ, size, header))
    }

    /// Whether the box of [size] bytes that starts at [at] is in the buffer.
    fn covers(&self, at: usize, size: usize) -> bool {
        at.checked_add(size).filter(|end| *end <= self.pending.len()).is_some()
    }

    /// Decrypts the samples of the current fragment whose bytes are all in, in table
    /// order, and stops at the first one that is not.
    fn decrypt_arrived(&mut self) -> io::Result<()> {
        let available_end = self.stream_offset + self.pending.len() as u64;
        let stream_offset = self.stream_offset;
        let Some(fragment) = self.fragment.as_mut() else {
            return Ok(());
        };
        let Fragment { samples, subsamples, next, .. } = fragment;
        while let Some(sample) = samples.get(*next) {
            let offset = sample.offset as u64;
            let Some(end) = offset.checked_add(sample.size as u64) else {
                return Err(invalid("decrypt: sample range overflow"));
            };
            if end > available_end {
                break;
            }
            if offset < stream_offset {
                return Err(invalid("decrypt: sample before the fragment"));
            }
            let base = usize::try_from(stream_offset).map_err(|_| invalid("decrypt: asset too large"))?;
            let start = sample.offset - base;
            let stop = start + sample.size;
            let out_start = self.output.len();
            self.output.extend_from_slice(&self.pending[start..stop]);
            let sample_aes = match sample.desc_index {
                0 => Some(&self.song_aes),
                1 => Some(&self.track_aes),
                _ => None,
            };
            if let Some(sample_aes) = sample_aes {
                let subsample_end = sample
                    .subsample_start
                    .checked_add(sample.subsample_count)
                    .ok_or_else(|| invalid("decrypt: subsample range overflow"))?;
                if subsample_end > subsamples.len() {
                    return Err(invalid("decrypt: subsample range exceeds table"));
                }
                let encryption = self
                    .encryption_info
                    .get(sample.desc_index)
                    .and_then(Option::as_ref)
                    .copied()
                    .unwrap_or(self.default_encryption);
                decrypt_sample_in_place(
                    &mut self.output[out_start..],
                    sample_aes,
                    sample,
                    &subsamples[sample.subsample_start..subsample_end],
                    encryption,
                    &mut self.scratch,
                )?;
            }
            self.sizes
                .push(u32::try_from(sample.size).map_err(|_| invalid("decrypt: sample too large"))?);
            *next += 1;
        }
        Ok(())
    }

    /// Forgets the bytes before the first sample still to be decrypted, so that a
    /// fragment of any size is held only up to its not yet decrypted tail.
    fn compact(&mut self) {
        let available_end = self.stream_offset + self.pending.len() as u64;
        let Some(fragment) = self.fragment.as_ref() else {
            return;
        };
        let frontier = match fragment.samples.get(fragment.next) {
            Some(_) => fragment.samples[fragment.next..]
                .iter()
                .map(|sample| sample.offset as u64)
                .min()
                .unwrap_or(available_end),
            None => fragment.end.min(available_end),
        };
        let dead = frontier.saturating_sub(self.stream_offset);
        if dead >= COMPACT_ABOVE {
            self.step_over(dead);
        }
    }

    /// Drops the first [count] buffered bytes; they are behind the stream from now on.
    fn step_over(&mut self, count: u64) {
        let count = usize::try_from(count)
            .unwrap_or(usize::MAX)
            .min(self.pending.len());
        self.pending.drain(..count);
        self.stream_offset += count as u64;
    }
}
