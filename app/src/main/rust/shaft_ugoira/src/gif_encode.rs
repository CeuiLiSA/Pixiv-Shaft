use std::io::Write;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};

use rayon::prelude::*;
use weezl::{encode::Encoder as LzwEncoder, BitOrder};

use crate::decode::{decode_file_native, DecodedFrame, NativeDecodeOutcome};
use crate::quantize::{Palette, WuHistogram, MAX_OPAQUE_COLORS};

const PALETTE_SAMPLE_PIXELS: usize = 180_000;
const PALETTE_SAMPLE_FRAMES: usize = 12;
const TARGET_BATCH_MEMORY_BYTES: usize = 32 * 1024 * 1024;
const MAX_BATCH_FRAMES: usize = 16;

const DISPOSAL_KEEP: u8 = 1;
const DISPOSAL_RESTORE_BG: u8 = 2;

#[derive(Debug)]
pub enum EncodeError {
    Cancelled,
    NoFrames,
    DimensionsTooLarge(u32, u32),
    Io(String),
    Internal(String),
}

impl std::fmt::Display for EncodeError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            EncodeError::Cancelled => write!(f, "GIF encoding cancelled"),
            EncodeError::NoFrames => write!(f, "no decodable frames to encode"),
            EncodeError::DimensionsTooLarge(w, h) => {
                write!(f, "frame dimensions exceed GIF 16-bit limit: {w}x{h}")
            }
            EncodeError::Io(msg) => write!(f, "GIF write failed: {msg}"),
            EncodeError::Internal(msg) => write!(f, "GIF encode error: {msg}"),
        }
    }
}

/// Host hooks for cancellation, progress updates, and fallback decoding of non-JPEG/PNG frames.
pub trait EncodeCallbacks {
    /// Invoked on the calling thread after each frame is processed (0..=100).
    /// Returning `Err(EncodeError::Cancelled)` aborts encoding immediately.
    fn on_progress(&mut self, percent: i32) -> Result<(), EncodeError>;

    /// Platform fallback decode (e.g. Android `BitmapFactory`) invoked only on the calling thread
    /// when fast native JPEG/PNG decoding returns `NeedFallback`.
    /// Returns `Ok(None)` if the frame is genuinely corrupt/unreadable (will be skipped).
    fn fallback_decode(&mut self, path: &str) -> Result<Option<DecodedFrame>, EncodeError>;
}

struct MappedFrame {
    delay_cs: u16,
    indices: Vec<u8>,
    has_source_alpha: bool,
}

enum DecodedSlot {
    Ready(DecodedFrame),
    NeedFallback,
    Skip,
}

/// Encodes an ordered sequence of frame image files + centisecond delays into a looping GIF89a
/// stream written directly to `writer`.
///
/// Pipeline:
/// 1. Sample up to 12 evenly distributed frames to train one global 255-color Xiaolin Wu palette
///    (eliminates per-frame palette shimmer and avoids repeating palette training N times).
/// 2. Stream frames in memory-bounded batches (`<= 32 MB` active frame budget) using `rayon`:
///    - Parallel disk read + native JPEG/PNG decode
///    - Parallel perceptual color mapping + deterministic 4x4 Bayer dithering
///    - Parallel inter-frame delta transparency + minimal dirty-rect cropping + LZW compression
/// 3. Write encoded frame blocks sequentially to `writer`, reporting progress per frame and
///    propagating cancellation/IO errors immediately.
pub fn encode_frames_to_gif<W: Write, C: EncodeCallbacks>(
    frame_paths: &[String],
    delays_cs: &[u16],
    repeat: u16,
    writer: &mut W,
    callbacks: &mut C,
) -> Result<(), EncodeError> {
    let total = frame_paths.len();
    if total == 0 || delays_cs.len() != total {
        return Err(EncodeError::NoFrames);
    }

    let cancel = AtomicBool::new(false);

    // 1. Sample evenly distributed frames to determine canvas size & build the global palette.
    let (canvas_w, canvas_h, palette) =
        build_global_palette(frame_paths, &cancel, callbacks)?;

    if canvas_w == 0 || canvas_h == 0 {
        return Err(EncodeError::NoFrames);
    }
    if canvas_w > u16::MAX as u32 || canvas_h > u16::MAX as u32 {
        return Err(EncodeError::DimensionsTooLarge(canvas_w, canvas_h));
    }

    let width = canvas_w as usize;
    let height = canvas_h as usize;

    // 2. Write GIF89a header, Logical Screen Descriptor, Global Color Table, and NETSCAPE2.0 loop.
    write_gif_header(writer, canvas_w as u16, canvas_h as u16, &palette, repeat)?;

    // 3. Process frames in memory-bounded parallel batches.
    let frame_rgb_bytes = width.saturating_mul(height).saturating_mul(3).max(1);
    let batch_size = (TARGET_BATCH_MEMORY_BYTES / frame_rgb_bytes).clamp(1, MAX_BATCH_FRAMES);

    let mut written_frames = 0usize;
    let mut first_frame_has_alpha: Option<bool> = None;
    // Reference canvas from the previous encoded frame: `Some(indices)` when the previous frame
    // was opaque with `DISPOSAL_KEEP`, or `None` when the next frame must render full-frame.
    let mut prev_canvas: Option<Vec<u8>> = None;
    // Hold the most recently encoded frame by 1 step so its disposal (and full-frame upgrade if
    // needed) can account for whether the *next* frame contains source transparency.
    struct PendingFrame {
        block: Vec<u8>,
        indices: Vec<u8>,
        delay_cs: u16,
        has_source_alpha: bool,
        is_full_frame: bool,
    }
    let mut pending: Option<PendingFrame> = None;

    for batch_start in (0..total).step_by(batch_size) {
        if cancel.load(Ordering::Relaxed) {
            return Err(EncodeError::Cancelled);
        }
        let batch_end = (batch_start + batch_size).min(total);
        let batch_paths = &frame_paths[batch_start..batch_end];
        let batch_delays = &delays_cs[batch_start..batch_end];

        // 3a. Decode batch in parallel (pure Rust JPEG/PNG, zero JNI calls inside rayon).
        let mut decoded_slots: Vec<DecodedSlot> = batch_paths
            .par_iter()
            .map(|path| {
                if cancel.load(Ordering::Relaxed) {
                    return DecodedSlot::Skip;
                }
                match decode_file_native(PathBuf::from(path).as_path()) {
                    NativeDecodeOutcome::Decoded(frame) => DecodedSlot::Ready(frame),
                    NativeDecodeOutcome::NeedFallback => DecodedSlot::NeedFallback,
                    NativeDecodeOutcome::IoError(_) => DecodedSlot::Skip,
                }
            })
            .collect();

        // Resolve any fallback decodes on the calling JNI thread.
        for (slot, path) in decoded_slots.iter_mut().zip(batch_paths.iter()) {
            if matches!(slot, DecodedSlot::NeedFallback) {
                match callbacks.fallback_decode(path)? {
                    Some(frame) => *slot = DecodedSlot::Ready(frame),
                    None => *slot = DecodedSlot::Skip,
                }
            }
        }

        // 3b. Normalize dimensions & map pixels to palette indices in parallel.
        let mut mapped_batch: Vec<Option<MappedFrame>> = decoded_slots
            .into_par_iter()
            .zip(batch_delays.par_iter())
            .map(|(slot, &delay_cs)| {
                if cancel.load(Ordering::Relaxed) {
                    return None;
                }
                let frame = match slot {
                    DecodedSlot::Ready(f) => f.normalize_to_canvas(canvas_w, canvas_h),
                    DecodedSlot::NeedFallback | DecodedSlot::Skip => return None,
                };
                let has_source_alpha = frame.has_transparency();
                let indices =
                    palette.map_frame(width, height, &frame.rgb, frame.alpha.as_deref());
                Some(MappedFrame {
                    delay_cs: delay_cs.max(1),
                    indices,
                    has_source_alpha,
                })
            })
            .collect();

        // 3c. Build per-frame reference pairs so inter-frame delta + LZW run fully in parallel.
        let valid_indices: Vec<usize> = mapped_batch
            .iter()
            .enumerate()
            .filter_map(|(i, m)| m.as_ref().map(|_| i))
            .collect();

        // Prepare (batch_local_idx, prev_ref_source, next_has_alpha_within_batch):
        // If the immediately following valid frame has source alpha, this frame must be emitted as
        // full-frame with DISPOSAL_RESTORE_BG so the entire canvas clears before transparent pixels.
        let mut ref_plan: Vec<(usize, Option<Option<usize>>, bool)> =
            Vec::with_capacity(valid_indices.len());
        let mut last_opaque: Option<Option<usize>> = prev_canvas.as_ref().map(|_| None);
        for (pos, &idx) in valid_indices.iter().enumerate() {
            let cur = mapped_batch[idx].as_ref().unwrap();
            let next_in_batch_has_alpha = valid_indices
                .get(pos + 1)
                .and_then(|&next_idx| mapped_batch[next_idx].as_ref())
                .is_some_and(|next| next.has_source_alpha);
            if cur.has_source_alpha {
                ref_plan.push((idx, None, true));
                // Source-alpha frames use DISPOSAL_RESTORE_BG, so the next frame must draw full-frame.
                last_opaque = None;
            } else if next_in_batch_has_alpha {
                // Opaque frame followed by a transparent frame: draw full-frame + RestoreBg.
                ref_plan.push((idx, None, true));
                last_opaque = None;
            } else {
                ref_plan.push((idx, last_opaque, false));
                last_opaque = Some(Some(idx));
            }
        }

        // 3d. Parallel delta-crop + LZW compression for all valid frames in the batch.
        let encoded_blocks: Vec<Result<(Vec<u8>, bool), EncodeError>> = ref_plan
            .par_iter()
            .map(|&(idx, prev_src, force_restore_bg)| {
                if cancel.load(Ordering::Relaxed) {
                    return Err(EncodeError::Cancelled);
                }
                let cur = mapped_batch[idx].as_ref().unwrap();
                let prev_slice: Option<&[u8]> = if force_restore_bg {
                    None
                } else {
                    match prev_src {
                        None => None,
                        Some(None) => prev_canvas.as_deref(),
                        Some(Some(prev_idx)) => {
                            Some(mapped_batch[prev_idx].as_ref().unwrap().indices.as_slice())
                        }
                    }
                };
                encode_single_frame_block(
                    width,
                    height,
                    &cur.indices,
                    prev_slice,
                    cur.has_source_alpha,
                    force_restore_bg,
                    cur.delay_cs,
                    &palette,
                )
            })
            .collect();

        // Map encoded blocks back onto batch positions for ordered flushing & per-frame progress.
        let mut block_by_pos: Vec<Option<(Vec<u8>, bool)>> = vec![None; batch_paths.len()];
        for (&(idx, _, _), res) in ref_plan.iter().zip(encoded_blocks.into_iter()) {
            block_by_pos[idx] = Some(res?);
        }

        // 3e. Flush frames sequentially (1-frame lookahead handles cross-batch opacity -> alpha).
        for (offset, maybe_block) in block_by_pos.into_iter().enumerate() {
            if let Some((block, is_full_frame)) = maybe_block {
                let mapped = mapped_batch[offset].take().unwrap();
                if first_frame_has_alpha.is_none() {
                    first_frame_has_alpha = Some(mapped.has_source_alpha);
                }
                if let Some(prev_frame) = pending.take() {
                    let final_block = finalize_frame_for_next(
                        prev_frame.block,
                        &prev_frame.indices,
                        prev_frame.delay_cs,
                        prev_frame.has_source_alpha,
                        prev_frame.is_full_frame,
                        mapped.has_source_alpha,
                        width,
                        height,
                        &palette,
                    )?;
                    writer
                        .write_all(&final_block)
                        .map_err(|e| EncodeError::Io(e.to_string()))?;
                    written_frames += 1;
                }
                pending = Some(PendingFrame {
                    block,
                    indices: mapped.indices,
                    delay_cs: mapped.delay_cs,
                    has_source_alpha: mapped.has_source_alpha,
                    is_full_frame,
                });
            }
            let global_idx = batch_start + offset;
            let pct = (((global_idx + 1) * 100) / total).clamp(1, 100) as i32;
            if let Err(err) = callbacks.on_progress(pct) {
                cancel.store(true, Ordering::Relaxed);
                return Err(err);
            }
        }

        // Update carry-over `prev_canvas` for the next batch.
        prev_canvas = match last_opaque {
            Some(None) => prev_canvas,
            Some(Some(_)) => pending
                .as_ref()
                .filter(|p| !p.has_source_alpha)
                .map(|p| p.indices.clone()),
            None => None,
        };
    }

    // Flush the final frame; when looping back to frame 0, clear the full canvas if frame 0 has alpha.
    if let Some(last_frame) = pending.take() {
        let loop_needs_clear = first_frame_has_alpha.unwrap_or(false);
        let final_block = finalize_frame_for_next(
            last_frame.block,
            &last_frame.indices,
            last_frame.delay_cs,
            last_frame.has_source_alpha,
            last_frame.is_full_frame,
            loop_needs_clear,
            width,
            height,
            &palette,
        )?;
        writer
            .write_all(&final_block)
            .map_err(|e| EncodeError::Io(e.to_string()))?;
        written_frames += 1;
    }

    if written_frames == 0 {
        return Err(EncodeError::NoFrames);
    }

    // GIF89a Trailer.
    writer
        .write_all(&[0x3B])
        .map_err(|e| EncodeError::Io(e.to_string()))?;
    writer
        .flush()
        .map_err(|e| EncodeError::Io(e.to_string()))?;
    Ok(())
}

fn build_global_palette<C: EncodeCallbacks>(
    frame_paths: &[String],
    cancel: &AtomicBool,
    callbacks: &mut C,
) -> Result<(u32, u32, Palette), EncodeError> {
    let total = frame_paths.len();
    let pick_count = total.min(PALETTE_SAMPLE_FRAMES);
    let mut sample_indices = Vec::with_capacity(pick_count);
    for p in 0..pick_count {
        let idx = (p * total) / pick_count;
        if sample_indices.last().copied() != Some(idx) {
            sample_indices.push(idx);
        }
    }

    // Decode sampled frames in parallel.
    let mut decoded: Vec<(usize, DecodedSlot)> = sample_indices
        .par_iter()
        .map(|&idx| {
            if cancel.load(Ordering::Relaxed) {
                return (idx, DecodedSlot::Skip);
            }
            let outcome = match decode_file_native(PathBuf::from(&frame_paths[idx]).as_path()) {
                NativeDecodeOutcome::Decoded(f) => DecodedSlot::Ready(f),
                NativeDecodeOutcome::NeedFallback => DecodedSlot::NeedFallback,
                NativeDecodeOutcome::IoError(_) => DecodedSlot::Skip,
            };
            (idx, outcome)
        })
        .collect();

    for (idx, slot) in &mut decoded {
        if matches!(slot, DecodedSlot::NeedFallback) {
            match callbacks.fallback_decode(&frame_paths[*idx])? {
                Some(f) => *slot = DecodedSlot::Ready(f),
                None => *slot = DecodedSlot::Skip,
            }
        }
    }

    let mut canvas_dims = decoded
        .first()
        .and_then(|(idx, slot)| match (*idx, slot) {
            (0, DecodedSlot::Ready(f)) => Some((f.width, f.height)),
            _ => None,
        });

    let mut sampled_frames: Vec<DecodedFrame> = decoded
        .into_iter()
        .filter_map(|(_, slot)| match slot {
            DecodedSlot::Ready(f) => Some(f),
            _ => None,
        })
        .collect();

    // If frame 0 failed to decode, scan linearly for the first valid frame so canvas dimensions
    // always match the very first decodable frame (identical to historical AnimatedGifEncoder).
    if canvas_dims.is_none() {
        for path in frame_paths {
            let maybe_frame = match decode_file_native(PathBuf::from(path).as_path()) {
                NativeDecodeOutcome::Decoded(f) => Some(f),
                NativeDecodeOutcome::NeedFallback => callbacks.fallback_decode(path)?,
                NativeDecodeOutcome::IoError(_) => None,
            };
            if let Some(f) = maybe_frame {
                canvas_dims = Some((f.width, f.height));
                if sampled_frames.is_empty() {
                    sampled_frames.push(f);
                }
                break;
            }
        }
    }

    let (canvas_w, canvas_h) = canvas_dims.ok_or(EncodeError::NoFrames)?;

    let per_frame_budget = (PALETTE_SAMPLE_PIXELS / sampled_frames.len()).max(1);
    let mut hist = WuHistogram::new();
    for frame in &sampled_frames {
        hist.add_sampled_frame(&frame.rgb, frame.alpha.as_deref(), per_frame_budget);
    }
    let palette = hist.build_palette(MAX_OPAQUE_COLORS);
    Ok((canvas_w, canvas_h, palette))
}

fn write_gif_header<W: Write>(
    writer: &mut W,
    width: u16,
    height: u16,
    palette: &Palette,
    repeat: u16,
) -> Result<(), EncodeError> {
    let mut header = Vec::with_capacity(6 + 7 + palette.table_size() * 3 + 19);
    // Signature & Version
    header.extend_from_slice(b"GIF89a");
    // Logical Screen Descriptor
    header.extend_from_slice(&width.to_le_bytes());
    header.extend_from_slice(&height.to_le_bytes());
    // GCT flag = 1, Color resolution = 7 (8 bits/channel), Sort = 0, GCT size = table_bits - 1
    let packed = 0x80u8 | (7u8 << 4) | (palette.table_bits - 1);
    header.push(packed);
    header.push(palette.transparent_idx); // background color index
    header.push(0); // pixel aspect ratio

    // Global Color Table
    header.extend_from_slice(&palette.to_gct_bytes());

    // NETSCAPE 2.0 Application Extension for looping (repeat = 0 => infinite)
    header.extend_from_slice(&[
        0x21, 0xFF, 0x0B, b'N', b'E', b'T', b'S', b'C', b'A', b'P', b'E', b'2', b'.', b'0', 0x03,
        0x01,
    ]);
    header.extend_from_slice(&repeat.to_le_bytes());
    header.push(0x00);

    writer
        .write_all(&header)
        .map_err(|e| EncodeError::Io(e.to_string()))
}

/// Ensures `block` will clear the entire canvas if `next_has_alpha` is true.
/// GIF's `DISPOSAL_RESTORE_BG` only clears the frame's own sub-rectangle, so if this frame was
/// delta-cropped across a batch boundary (or at the tail before looping back to a transparent
/// frame 0), re-encode it full-frame with `DISPOSAL_RESTORE_BG`.
#[allow(clippy::too_many_arguments)]
fn finalize_frame_for_next(
    mut block: Vec<u8>,
    indices: &[u8],
    delay_cs: u16,
    has_source_alpha: bool,
    is_full_frame: bool,
    next_has_alpha: bool,
    width: usize,
    height: usize,
    palette: &Palette,
) -> Result<Vec<u8>, EncodeError> {
    if !next_has_alpha || has_source_alpha {
        return Ok(block);
    }
    if is_full_frame {
        // GCE packed byte is at offset 3: set disposal bits (4..2) to DISPOSAL_RESTORE_BG.
        if block.len() > 3 {
            block[3] = (block[3] & 0b1110_0011) | (DISPOSAL_RESTORE_BG << 2);
        }
        return Ok(block);
    }
    let (reencoded, _) = encode_single_frame_block(
        width,
        height,
        indices,
        None,
        false,
        true,
        delay_cs,
        palette,
    )?;
    Ok(reencoded)
}

#[allow(clippy::too_many_arguments)]
fn encode_single_frame_block(
    width: usize,
    height: usize,
    cur: &[u8],
    prev: Option<&[u8]>,
    has_source_alpha: bool,
    force_restore_bg: bool,
    delay_cs: u16,
    palette: &Palette,
) -> Result<(Vec<u8>, bool), EncodeError> {
    let trans = palette.transparent_idx;

    let (left, top, sub_w, sub_h, disposal, has_trans, is_full_frame, sub_pixels): (
        u16,
        u16,
        u16,
        u16,
        u8,
        bool,
        bool,
        Vec<u8>,
    ) = if has_source_alpha {
        // Source-alpha frame: write full frame and restore background before next frame.
        (
            0,
            0,
            width as u16,
            height as u16,
            DISPOSAL_RESTORE_BG,
            true,
            true,
            cur.to_vec(),
        )
    } else if let Some(prev_canvas) = prev {
        // Compute tight bounding box of pixels that changed from previous canvas.
        let mut min_x = width;
        let mut min_y = height;
        let mut max_x = 0usize;
        let mut max_y = 0usize;

        for y in 0..height {
            let row = y * width;
            let cur_row = &cur[row..row + width];
            let prev_row = &prev_canvas[row..row + width];
            if cur_row == prev_row {
                continue;
            }
            if y < min_y {
                min_y = y;
            }
            max_y = y;
            // Scan left edge
            let mut x = 0;
            while x < min_x && cur_row[x] == prev_row[x] {
                x += 1;
            }
            if x < min_x && cur_row[x] != prev_row[x] {
                min_x = x;
            }
            // Scan right edge
            let mut rx = width - 1;
            while rx > max_x && cur_row[rx] == prev_row[rx] {
                rx -= 1;
            }
            if cur_row[rx] != prev_row[rx] && rx > max_x {
                max_x = rx;
            }
        }

        if min_x > max_x || min_y > max_y {
            // Identical frame: emit a 1x1 transparent frame preserving exact delay timing.
            (0, 0, 1, 1, DISPOSAL_KEEP, true, false, vec![trans])
        } else {
            let sw = max_x - min_x + 1;
            let sh = max_y - min_y + 1;
            let mut sub = Vec::with_capacity(sw * sh);
            let mut used_trans = false;
            for y in min_y..=max_y {
                let row = y * width;
                for x in min_x..=max_x {
                    let p = row + x;
                    let c = cur[p];
                    if c == prev_canvas[p] {
                        sub.push(trans);
                        used_trans = true;
                    } else {
                        sub.push(c);
                    }
                }
            }
            (
                min_x as u16,
                min_y as u16,
                sw as u16,
                sh as u16,
                DISPOSAL_KEEP,
                used_trans,
                min_x == 0 && min_y == 0 && sw == width && sh == height,
                sub,
            )
        }
    } else {
        // First frame (or frame following/preceding a RestoreBg frame): full opaque canvas so
        // loop wrap or subsequent transparent frames never suffer ghosting.
        let disp = if force_restore_bg {
            DISPOSAL_RESTORE_BG
        } else {
            DISPOSAL_KEEP
        };
        (
            0,
            0,
            width as u16,
            height as u16,
            disp,
            false,
            true,
            cur.to_vec(),
        )
    };

    let min_code_size = palette.min_code_size();
    let lzw_bytes = lzw_encode_all(min_code_size, &sub_pixels)?;

    let mut out = Vec::with_capacity(8 + 10 + 1 + lzw_bytes.len() + lzw_bytes.len() / 255 + 4);

    // Graphic Control Extension
    let gce_packed = (disposal << 2) | u8::from(has_trans);
    out.extend_from_slice(&[0x21, 0xF9, 0x04, gce_packed]);
    out.extend_from_slice(&delay_cs.to_le_bytes());
    out.push(if has_trans { trans } else { 0 });
    out.push(0x00);

    // Image Descriptor (no LCT, non-interlaced)
    out.push(0x2C);
    out.extend_from_slice(&left.to_le_bytes());
    out.extend_from_slice(&top.to_le_bytes());
    out.extend_from_slice(&sub_w.to_le_bytes());
    out.extend_from_slice(&sub_h.to_le_bytes());
    out.push(0x00);

    // LZW minimum code size + sub-blocks (max 255 bytes each) + block terminator
    out.push(min_code_size);
    for chunk in lzw_bytes.chunks(255) {
        out.push(chunk.len() as u8);
        out.extend_from_slice(chunk);
    }
    out.push(0x00);

    Ok((out, is_full_frame))
}

fn lzw_encode_all(min_code_size: u8, pixels: &[u8]) -> Result<Vec<u8>, EncodeError> {
    let mut encoder = LzwEncoder::new(BitOrder::Lsb, min_code_size);
    let mut out = Vec::with_capacity((pixels.len() / 2).max(64));
    encoder
        .into_vec(&mut out)
        .encode_all(pixels)
        .status
        .map_err(|e| EncodeError::Internal(format!("LZW encode failed: {e:?}")))?;
    Ok(out)
}
