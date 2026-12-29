use std::fs;
use std::path::Path;

use zune_jpeg::zune_core::colorspace::ColorSpace;
use zune_jpeg::zune_core::options::DecoderOptions;
use zune_jpeg::JpegDecoder;

/// Decoded 8-bit frame in row-major order.
/// `rgb` always has length `width * height * 3`.
/// `alpha` is `Some` (length `width * height`) only when the frame actually contains
/// at least one transparent pixel (`alpha < 128`).
#[derive(Debug, Clone)]
pub struct DecodedFrame {
    pub width: u32,
    pub height: u32,
    pub rgb: Vec<u8>,
    pub alpha: Option<Vec<u8>>,
}

impl DecodedFrame {
    pub fn has_transparency(&self) -> bool {
        self.alpha.is_some()
    }

    /// Creates a `DecodedFrame` from packed 4-byte RGBA pixels (straight/unpremultiplied).
    pub fn from_rgba(width: u32, height: u32, rgba: &[u8]) -> Result<Self, String> {
        let pixel_count = (width as usize)
            .checked_mul(height as usize)
            .ok_or_else(|| "frame dimensions overflow".to_string())?;
        let expected_len = pixel_count
            .checked_mul(4)
            .ok_or_else(|| "RGBA buffer size overflow".to_string())?;
        if rgba.len() < expected_len {
            return Err(format!(
                "RGBA buffer too short: got {}, expected {}",
                rgba.len(),
                expected_len
            ));
        }

        let mut rgb = Vec::with_capacity(pixel_count * 3);
        let mut has_transparent = false;
        for px in rgba[..expected_len].chunks_exact(4) {
            rgb.push(px[0]);
            rgb.push(px[1]);
            rgb.push(px[2]);
            if px[3] < 128 {
                has_transparent = true;
            }
        }
        let alpha = if has_transparent {
            let mut a = Vec::with_capacity(pixel_count);
            for px in rgba[..expected_len].chunks_exact(4) {
                a.push(px[3]);
            }
            Some(a)
        } else {
            None
        };
        Ok(Self {
            width,
            height,
            rgb,
            alpha,
        })
    }

    /// Normalizes the frame onto a `target_w x target_h` canvas (top-left aligned, zero-padded),
    /// matching the historical `AnimatedGifEncoder` behaviour when frame dimensions differ.
    pub fn normalize_to_canvas(self, target_w: u32, target_h: u32) -> Self {
        if self.width == target_w && self.height == target_h {
            return self;
        }
        let tw = target_w as usize;
        let th = target_h as usize;
        let sw = self.width as usize;
        let sh = self.height as usize;
        let copy_w = sw.min(tw);
        let copy_h = sh.min(th);

        let mut out_rgb = vec![0u8; tw * th * 3];
        for y in 0..copy_h {
            let src_start = y * sw * 3;
            let dst_start = y * tw * 3;
            out_rgb[dst_start..dst_start + copy_w * 3]
                .copy_from_slice(&self.rgb[src_start..src_start + copy_w * 3]);
        }

        let out_alpha = self.alpha.map(|src_a| {
            let mut dst_a = vec![0u8; tw * th];
            for y in 0..copy_h {
                let src_start = y * sw;
                let dst_start = y * tw;
                dst_a[dst_start..dst_start + copy_w]
                    .copy_from_slice(&src_a[src_start..src_start + copy_w]);
            }
            dst_a
        });

        Self {
            width: target_w,
            height: target_h,
            rgb: out_rgb,
            alpha: out_alpha,
        }
    }
}

pub enum NativeDecodeOutcome {
    Decoded(DecodedFrame),
    /// Format unsupported by the fast native decoders (e.g. WebP / BMP / CMYK JPEG).
    /// Caller may try the platform `BitmapFactory` fallback on the JNI thread.
    NeedFallback,
    /// File does not exist or cannot be read.
    IoError(String),
}

const PNG_MAGIC: [u8; 8] = [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A];

/// Decodes a JPEG or PNG image directly from disk without touching JVM memory.
pub fn decode_file_native(path: &Path) -> NativeDecodeOutcome {
    let bytes = match fs::read(path) {
        Ok(b) => b,
        Err(e) => return NativeDecodeOutcome::IoError(e.to_string()),
    };
    decode_bytes_native(&bytes)
}

pub fn decode_bytes_native(bytes: &[u8]) -> NativeDecodeOutcome {
    if bytes.len() >= 2 && bytes[0] == 0xFF && bytes[1] == 0xD8 {
        match decode_jpeg(bytes) {
            Ok(frame) => NativeDecodeOutcome::Decoded(frame),
            Err(_) => NativeDecodeOutcome::NeedFallback,
        }
    } else if bytes.len() >= 8 && bytes[..8] == PNG_MAGIC {
        match decode_png(bytes) {
            Ok(frame) => NativeDecodeOutcome::Decoded(frame),
            Err(_) => NativeDecodeOutcome::NeedFallback,
        }
    } else {
        NativeDecodeOutcome::NeedFallback
    }
}

fn decode_jpeg(bytes: &[u8]) -> Result<DecodedFrame, String> {
    let options = DecoderOptions::default().jpeg_set_out_colorspace(ColorSpace::RGB);
    let mut decoder = JpegDecoder::new_with_options(bytes, options);
    let raw = decoder.decode().map_err(|e| format!("{e:?}"))?;
    let info = decoder
        .info()
        .ok_or_else(|| "missing JPEG header info".to_string())?;
    let width = info.width as u32;
    let height = info.height as u32;
    if width == 0 || height == 0 {
        return Err("zero-sized JPEG".to_string());
    }
    let pixel_count = (width as usize)
        .checked_mul(height as usize)
        .ok_or_else(|| "JPEG dimensions overflow".to_string())?;
    let expected_rgb = pixel_count
        .checked_mul(3)
        .ok_or_else(|| "JPEG RGB buffer size overflow".to_string())?;

    let rgb = if raw.len() == expected_rgb {
        raw
    } else if raw.len() == pixel_count {
        // Grayscale (1-component Luma) JPEG: zune-jpeg preserves single-channel output even when
        // RGB is requested. Expand directly to RGB so monochrome manga ugoira stay 100% native.
        let mut expanded = Vec::with_capacity(expected_rgb);
        for &g in &raw {
            expanded.push(g);
            expanded.push(g);
            expanded.push(g);
        }
        expanded
    } else {
        return Err(format!(
            "unexpected JPEG output buffer length: {} (pixels={})",
            raw.len(),
            pixel_count
        ));
    };
    Ok(DecodedFrame {
        width,
        height,
        rgb,
        alpha: None,
    })
}

fn decode_png(bytes: &[u8]) -> Result<DecodedFrame, String> {
    let mut decoder = png::Decoder::new(bytes);
    decoder.set_transformations(png::Transformations::EXPAND | png::Transformations::STRIP_16);
    let mut reader = decoder.read_info().map_err(|e| e.to_string())?;
    let buf_size = reader.output_buffer_size();
    let mut buf = vec![0u8; buf_size];
    let info = reader.next_frame(&mut buf).map_err(|e| e.to_string())?;
    let width = info.width;
    let height = info.height;
    if width == 0 || height == 0 {
        return Err("zero-sized PNG".to_string());
    }
    let data = &buf[..info.buffer_size()];
    let pixel_count = (width as usize)
        .checked_mul(height as usize)
        .ok_or_else(|| "PNG dimensions overflow".to_string())?;

    match info.color_type {
        png::ColorType::Rgb => {
            if data.len() < pixel_count * 3 {
                return Err("truncated PNG RGB frame".to_string());
            }
            Ok(DecodedFrame {
                width,
                height,
                rgb: data[..pixel_count * 3].to_vec(),
                alpha: None,
            })
        }
        png::ColorType::Rgba => DecodedFrame::from_rgba(width, height, data),
        png::ColorType::Grayscale => {
            if data.len() < pixel_count {
                return Err("truncated PNG Grayscale frame".to_string());
            }
            let mut rgb = Vec::with_capacity(pixel_count * 3);
            for &g in &data[..pixel_count] {
                rgb.push(g);
                rgb.push(g);
                rgb.push(g);
            }
            Ok(DecodedFrame {
                width,
                height,
                rgb,
                alpha: None,
            })
        }
        png::ColorType::GrayscaleAlpha => {
            if data.len() < pixel_count * 2 {
                return Err("truncated PNG GrayscaleAlpha frame".to_string());
            }
            let mut rgb = Vec::with_capacity(pixel_count * 3);
            let mut has_transparent = false;
            for px in data[..pixel_count * 2].chunks_exact(2) {
                let g = px[0];
                rgb.push(g);
                rgb.push(g);
                rgb.push(g);
                if px[1] < 128 {
                    has_transparent = true;
                }
            }
            let alpha = if has_transparent {
                Some(
                    data[..pixel_count * 2]
                        .chunks_exact(2)
                        .map(|px| px[1])
                        .collect(),
                )
            } else {
                None
            };
            Ok(DecodedFrame {
                width,
                height,
                rgb,
                alpha,
            })
        }
        png::ColorType::Indexed => Err("unexpected unexpanded indexed PNG".to_string()),
    }
}
