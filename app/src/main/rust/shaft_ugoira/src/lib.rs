pub mod decode;
pub mod gif_encode;
pub mod jni_bridge;
pub mod quantize;

#[cfg(test)]
mod tests {
    use std::fs;
    use std::path::Path;
    use std::time::Instant;

    use crate::decode::DecodedFrame;
    use crate::gif_encode::{encode_frames_to_gif, EncodeCallbacks, EncodeError};

    struct TestCallbacks {
        progress_history: Vec<i32>,
        cancel_at: Option<i32>,
        fallback_calls: usize,
        fallback_frame: Option<DecodedFrame>,
    }

    impl TestCallbacks {
        fn new() -> Self {
            Self {
                progress_history: Vec::new(),
                cancel_at: None,
                fallback_calls: 0,
                fallback_frame: None,
            }
        }
    }

    impl EncodeCallbacks for TestCallbacks {
        fn on_progress(&mut self, percent: i32) -> Result<(), EncodeError> {
            self.progress_history.push(percent);
            if self.cancel_at.is_some_and(|c| percent >= c) {
                return Err(EncodeError::Cancelled);
            }
            Ok(())
        }

        fn fallback_decode(&mut self, _path: &str) -> Result<Option<DecodedFrame>, EncodeError> {
            self.fallback_calls += 1;
            Ok(self.fallback_frame.clone())
        }
    }

    fn write_png_rgb(path: &Path, width: u32, height: u32, rgb: &[u8]) {
        let file = fs::File::create(path).unwrap();
        let mut encoder = png::Encoder::new(file, width, height);
        encoder.set_color(png::ColorType::Rgb);
        encoder.set_depth(png::BitDepth::Eight);
        let mut writer = encoder.write_header().unwrap();
        writer.write_image_data(rgb).unwrap();
    }

    fn write_png_rgba(path: &Path, width: u32, height: u32, rgba: &[u8]) {
        let file = fs::File::create(path).unwrap();
        let mut encoder = png::Encoder::new(file, width, height);
        encoder.set_color(png::ColorType::Rgba);
        encoder.set_depth(png::BitDepth::Eight);
        let mut writer = encoder.write_header().unwrap();
        writer.write_image_data(rgba).unwrap();
    }

    /// Reconstructs all frames of an encoded GIF using the independent `gif` crate decoder,
    /// applying disposal rules onto an RGBA canvas just like a compliant GIF viewer.
    fn decode_gif_all_frames(gif_bytes: &[u8]) -> (u16, u16, Vec<(u16, Vec<u8>)>) {
        let mut opts = gif::DecodeOptions::new();
        opts.set_color_output(gif::ColorOutput::RGBA);
        let mut decoder = opts.read_info(gif_bytes).unwrap();
        let w = decoder.width() as usize;
        let h = decoder.height() as usize;
        let mut canvas = vec![0u8; w * h * 4];
        let mut out = Vec::new();

        while let Some(frame) = decoder.read_next_frame().unwrap() {
            let fw = frame.width as usize;
            let fh = frame.height as usize;
            let fx = frame.left as usize;
            let fy = frame.top as usize;
            for y in 0..fh {
                for x in 0..fw {
                    let s = (y * fw + x) * 4;
                    let a = frame.buffer[s + 3];
                    if a > 0 {
                        let d = ((fy + y) * w + (fx + x)) * 4;
                        canvas[d..d + 4].copy_from_slice(&frame.buffer[s..s + 4]);
                    }
                }
            }
            out.push((frame.delay, canvas.clone()));
            if frame.dispose == gif::DisposalMethod::Background {
                for y in 0..fh {
                    for x in 0..fw {
                        let d = ((fy + y) * w + (fx + x)) * 4;
                        canvas[d..d + 4].copy_from_slice(&[0, 0, 0, 0]);
                    }
                }
            }
        }
        (w as u16, h as u16, out)
    }

    #[test]
    fn roundtrip_opaque_animation_with_delta_compression_and_loop() {
        let dir = tempfile::tempdir().unwrap();
        let w = 128u32;
        let h = 96u32;
        let mut paths = Vec::new();
        let mut src_frames = Vec::new();

        for f in 0..10u32 {
            let mut rgb = vec![0u8; (w * h * 3) as usize];
            for y in 0..h {
                for x in 0..w {
                    let off = ((y * w + x) * 3) as usize;
                    // Static smooth sky background + moving red/yellow sprite
                    let in_sprite = x >= 10 + f * 8 && x < 30 + f * 8 && y >= 24 && y < 56;
                    if in_sprite {
                        rgb[off] = 230;
                        rgb[off + 1] = (40 + f * 15) as u8;
                        rgb[off + 2] = 30;
                    } else {
                        rgb[off] = (30 + (x * 120 / w)) as u8;
                        rgb[off + 1] = (90 + (y * 120 / h)) as u8;
                        rgb[off + 2] = 220;
                    }
                }
            }
            let p = dir.path().join(format!("{f:06}.png"));
            write_png_rgb(&p, w, h, &rgb);
            paths.push(p.to_string_lossy().into_owned());
            src_frames.push(rgb);
        }

        let delays = vec![3, 2, 3, 2, 4, 4, 5, 5, 6, 10];
        let mut out = Vec::new();
        let mut cb = TestCallbacks::new();
        encode_frames_to_gif(&paths, &delays, 0, &mut out, &mut cb).unwrap();

        assert_eq!(cb.progress_history.len(), 10);
        assert_eq!(*cb.progress_history.last().unwrap(), 100);
        assert!(out.starts_with(b"GIF89a"));
        assert!(out.windows(11).any(|win| win == b"NETSCAPE2.0"));
        assert_eq!(*out.last().unwrap(), 0x3B);

        let (dw, dh, decoded) = decode_gif_all_frames(&out);
        assert_eq!((dw, dh), (w as u16, h as u16));
        assert_eq!(decoded.len(), 10);

        for (i, ((delay, rgba), orig_rgb)) in decoded.iter().zip(src_frames.iter()).enumerate() {
            assert_eq!(*delay, delays[i], "frame {i} delay mismatch");
            // Verify RMSE stays very low (< 8.0 per channel) across every reconstructed frame.
            let mut sum_sq = 0f64;
            let n = (w * h) as usize;
            for p in 0..n {
                assert_eq!(rgba[p * 4 + 3], 255);
                for c in 0..3 {
                    let diff = rgba[p * 4 + c] as f64 - orig_rgb[p * 3 + c] as f64;
                    sum_sq += diff * diff;
                }
            }
            let rmse = (sum_sq / (n as f64 * 3.0)).sqrt();
            assert!(rmse < 8.0, "frame {i} RMSE too high: {rmse:.2}");
        }
    }

    #[test]
    fn identical_consecutive_frames_compress_to_tiny_delta() {
        let dir = tempfile::tempdir().unwrap();
        let w = 200u32;
        let h = 200u32;
        let mut rgb = vec![0u8; (w * h * 3) as usize];
        for y in 0..h {
            for x in 0..w {
                let off = ((y * w + x) * 3) as usize;
                rgb[off] = (x * 255 / w) as u8;
                rgb[off + 1] = (y * 255 / h) as u8;
                rgb[off + 2] = ((x ^ y) & 0xFF) as u8;
            }
        }
        let mut paths = Vec::new();
        for f in 0..20 {
            let p = dir.path().join(format!("{f:06}.png"));
            write_png_rgb(&p, w, h, &rgb);
            paths.push(p.to_string_lossy().into_owned());
        }
        let delays = vec![5; 20];
        let mut out = Vec::new();
        let mut cb = TestCallbacks::new();
        encode_frames_to_gif(&paths, &delays, 0, &mut out, &mut cb).unwrap();

        let (_, _, decoded) = decode_gif_all_frames(&out);
        assert_eq!(decoded.len(), 20);
        // 19 identical frames should add almost zero bytes (each 1x1 transparent frame is ~25 bytes).
        assert!(
            out.len() < 40_000,
            "expected tight delta compression for identical frames, got {} bytes",
            out.len()
        );
        for f in 1..20 {
            assert_eq!(decoded[f].1, decoded[0].1);
        }
    }

    #[test]
    fn transparent_png_frames_preserve_alpha_without_ghosting() {
        let dir = tempfile::tempdir().unwrap();
        let w = 32u32;
        let h = 32u32;
        let mut paths = Vec::new();

        for f in 0..3u32 {
            let mut rgba = vec![0u8; (w * h * 4) as usize];
            // Draw an opaque 8x8 square at different positions; rest is transparent.
            let sx = f * 10;
            for y in 4..12 {
                for x in sx..(sx + 8) {
                    let off = ((y * w + x) * 4) as usize;
                    rgba[off] = 250;
                    rgba[off + 1] = 20;
                    rgba[off + 2] = 40;
                    rgba[off + 3] = 255;
                }
            }
            let p = dir.path().join(format!("{f:06}.png"));
            write_png_rgba(&p, w, h, &rgba);
            paths.push(p.to_string_lossy().into_owned());
        }

        let delays = vec![10, 10, 10];
        let mut out = Vec::new();
        let mut cb = TestCallbacks::new();
        encode_frames_to_gif(&paths, &delays, 0, &mut out, &mut cb).unwrap();

        let (_, _, decoded) = decode_gif_all_frames(&out);
        assert_eq!(decoded.len(), 3);
        // Frame 1's square is at x=10..18; frame 0's square at x=0..8 must be cleared (alpha=0).
        let old_pixel_idx = (6 * w as usize + 2) * 4;
        assert_eq!(decoded[1].1[old_pixel_idx + 3], 0);
        let new_pixel_idx = (6 * w as usize + 12) * 4;
        assert_eq!(decoded[1].1[new_pixel_idx + 3], 255);
    }

    #[test]
    fn mixed_opaque_then_transparent_and_loop_wrap_have_no_ghosting() {
        let dir = tempfile::tempdir().unwrap();
        let w = 32u32;
        let h = 32u32;

        // Scenario A: opaque frame 0 -> small-delta opaque frame 1 -> transparent frame 2.
        let p0 = dir.path().join("a0.png");
        let p1 = dir.path().join("a1.png");
        let p2 = dir.path().join("a2.png");
        let mut f0 = vec![200u8; (w * h * 3) as usize];
        write_png_rgb(&p0, w, h, &f0);
        // Modify only a 4x4 patch in the middle so frame 1 would normally delta-crop to 4x4.
        for y in 12..16 {
            for x in 12..16 {
                let o = ((y * w + x) * 3) as usize;
                f0[o] = 20;
                f0[o + 1] = 30;
                f0[o + 2] = 240;
            }
        }
        write_png_rgb(&p1, w, h, &f0);
        // Frame 2 is transparent except for an 8x8 opaque square in the top-left corner.
        let mut f2 = vec![0u8; (w * h * 4) as usize];
        for y in 0..8 {
            for x in 0..8 {
                let o = ((y * w + x) * 4) as usize;
                f2[o] = 240;
                f2[o + 1] = 20;
                f2[o + 2] = 20;
                f2[o + 3] = 255;
            }
        }
        write_png_rgba(&p2, w, h, &f2);

        let paths_a = vec![
            p0.to_string_lossy().into_owned(),
            p1.to_string_lossy().into_owned(),
            p2.to_string_lossy().into_owned(),
        ];
        let mut out_a = Vec::new();
        let mut cb_a = TestCallbacks::new();
        encode_frames_to_gif(&paths_a, &[5, 5, 5], 0, &mut out_a, &mut cb_a).unwrap();

        let (_, _, decoded_a) = decode_gif_all_frames(&out_a);
        assert_eq!(decoded_a.len(), 3);
        // On frame 2, pixels outside (0..8, 0..8) must be transparent (no ghosting from frame 0/1).
        let ghost_corner = (28 * w as usize + 28) * 4;
        assert_eq!(
            decoded_a[2].1[ghost_corner + 3],
            0,
            "opaque frame before transparent frame leaked ghost pixels outside delta rect"
        );
        let ghost_center = (14 * w as usize + 14) * 4;
        assert_eq!(decoded_a[2].1[ghost_center + 3], 0);
        assert_eq!(decoded_a[2].1[(2 * w as usize + 2) * 4 + 3], 255);

        // Scenario B: transparent frame 0 -> opaque tail frame 1; verify loop wrap clears full canvas.
        let paths_b = vec![
            p2.to_string_lossy().into_owned(),
            p0.to_string_lossy().into_owned(),
        ];
        let mut out_b = Vec::new();
        let mut cb_b = TestCallbacks::new();
        encode_frames_to_gif(&paths_b, &[5, 5], 0, &mut out_b, &mut cb_b).unwrap();

        let mut opts = gif::DecodeOptions::new();
        opts.set_color_output(gif::ColorOutput::RGBA);
        let mut dec = opts.read_info(out_b.as_slice()).unwrap();
        let _first = dec.read_next_frame().unwrap().unwrap().clone();
        let tail = dec.read_next_frame().unwrap().unwrap().clone();
        assert_eq!(tail.dispose, gif::DisposalMethod::Background);
        assert_eq!((tail.left, tail.top, tail.width, tail.height), (0, 0, w as u16, h as u16));
    }

    #[test]
    fn single_solid_color_and_pure_black_white_are_exact() {
        let dir = tempfile::tempdir().unwrap();
        let p0 = dir.path().join("solid.png");
        write_png_rgb(&p0, 16, 16, &vec![255u8; 16 * 16 * 3]);

        let mut out = Vec::new();
        let mut cb = TestCallbacks::new();
        encode_frames_to_gif(&[p0.to_string_lossy().into_owned()], &[10], 0, &mut out, &mut cb)
            .unwrap();
        let (_, _, decoded) = decode_gif_all_frames(&out);
        assert_eq!(decoded.len(), 1);
        assert_eq!(&decoded[0].1[0..4], &[255, 255, 255, 255]);

        // Verify 6-bit LUT endpoints map pure black (0,0,0) and pure white (255,255,255)
        // exactly without bucket-center bias even when a near-black color (3,3,3) is present.
        let pal = crate::quantize::Palette::from_colors(vec![[0, 0, 0], [3, 3, 3], [255, 255, 255]]);
        assert_eq!(pal.nearest(0, 0, 0), 0);
        assert_eq!(pal.nearest(255, 255, 255), 2);
    }

    #[test]
    fn grayscale_jpeg_indexed_trns_png_and_16bit_png_decode_cleanly() {
        let dir = tempfile::tempdir().unwrap();
        let w = 24u16;
        let h = 24u16;

        // 1) Grayscale JPEG (monochrome manga ugoira)
        let p_gray_jpg = dir.path().join("000.jpg");
        let gray: Vec<u8> = (0..(w as usize * h as usize)).map(|i| (i % 256) as u8).collect();
        jpeg_encoder::Encoder::new_file(&p_gray_jpg, 90)
            .unwrap()
            .encode(&gray, w, h, jpeg_encoder::ColorType::Luma)
            .unwrap();

        // 2) Indexed PNG with tRNS alpha chunk (index 0 transparent, index 1 red)
        let p_idx_png = dir.path().join("001.png");
        {
            let file = fs::File::create(&p_idx_png).unwrap();
            let mut enc = png::Encoder::new(file, w as u32, h as u32);
            enc.set_color(png::ColorType::Indexed);
            enc.set_depth(png::BitDepth::Eight);
            enc.set_palette(vec![0, 0, 0, 240, 20, 40]);
            enc.set_trns(vec![0, 255]);
            let mut writer = enc.write_header().unwrap();
            let mut data = vec![0u8; w as usize * h as usize];
            for y in 0..8 {
                for x in 0..8 {
                    data[y * w as usize + x] = 1;
                }
            }
            writer.write_image_data(&data).unwrap();
        }

        // 3) 16-bit RGB PNG
        let p_16_png = dir.path().join("002.png");
        {
            let file = fs::File::create(&p_16_png).unwrap();
            let mut enc = png::Encoder::new(file, w as u32, h as u32);
            enc.set_color(png::ColorType::Rgb);
            enc.set_depth(png::BitDepth::Sixteen);
            let mut writer = enc.write_header().unwrap();
            let mut data = Vec::with_capacity(w as usize * h as usize * 6);
            for _ in 0..(w as usize * h as usize) {
                data.extend_from_slice(&[0x20, 0x00, 0x80, 0x00, 0xE0, 0x00]);
            }
            writer.write_image_data(&data).unwrap();
        }

        let paths = vec![
            p_gray_jpg.to_string_lossy().into_owned(),
            p_idx_png.to_string_lossy().into_owned(),
            p_16_png.to_string_lossy().into_owned(),
        ];
        let mut out = Vec::new();
        let mut cb = TestCallbacks::new();
        encode_frames_to_gif(&paths, &[5, 6, 7], 0, &mut out, &mut cb).unwrap();
        assert_eq!(cb.fallback_calls, 0, "all 3 special formats should decode natively");

        let (dw, dh, decoded) = decode_gif_all_frames(&out);
        assert_eq!((dw, dh), (w, h));
        assert_eq!(decoded.len(), 3);
        // Frame 1 (indexed + tRNS): (2,2) opaque red, (20,20) transparent (no ghost from frame 0)
        assert_eq!(decoded[1].1[(2 * w as usize + 2) * 4 + 3], 255);
        assert_eq!(decoded[1].1[(20 * w as usize + 20) * 4 + 3], 0);
        // Frame 2 (16-bit RGB): opaque bluish pixel
        assert_eq!(decoded[2].1[3], 255);
    }

    #[test]
    fn cross_batch_opaque_to_transparent_and_concurrent_encodes_are_safe() {
        let dir = tempfile::tempdir().unwrap();
        let w = 24u32;
        let h = 24u32;
        let mut paths = Vec::new();
        // 16 opaque frames (fills entire batch 0 of MAX_BATCH_FRAMES=16), followed by a transparent frame 16.
        for f in 0..16u32 {
            let mut rgb = vec![180u8; (w * h * 3) as usize];
            let x = (f % 12) as usize;
            let off = (4 * w as usize + x) * 3;
            rgb[off] = 20;
            rgb[off + 1] = 40;
            rgb[off + 2] = 240;
            let p = dir.path().join(format!("{f:06}.png"));
            write_png_rgb(&p, w, h, &rgb);
            paths.push(p.to_string_lossy().into_owned());
        }
        let mut alpha_rgba = vec![0u8; (w * h * 4) as usize];
        for y in 0..6 {
            for x in 0..6 {
                let off = ((y * w + x) * 4) as usize;
                alpha_rgba[off] = 250;
                alpha_rgba[off + 1] = 200;
                alpha_rgba[off + 2] = 30;
                alpha_rgba[off + 3] = 255;
            }
        }
        let p16 = dir.path().join("000016.png");
        write_png_rgba(&p16, w, h, &alpha_rgba);
        paths.push(p16.to_string_lossy().into_owned());

        // Run 4 concurrent encodes simultaneously on different threads to verify thread-safety.
        let handles: Vec<_> = (0..4)
            .map(|_| {
                let p = paths.clone();
                std::thread::spawn(move || {
                    let mut out = Vec::new();
                    let mut cb = TestCallbacks::new();
                    encode_frames_to_gif(&p, &vec![4; p.len()], 0, &mut out, &mut cb).unwrap();
                    let (_, _, decoded) = decode_gif_all_frames(&out);
                    assert_eq!(decoded.len(), 17);
                    // Frame 16 outside (0..6, 0..6) must be transparent (batch-0 tail upgraded to full RestoreBg).
                    assert_eq!(decoded[16].1[(20 * w as usize + 20) * 4 + 3], 0);
                    assert_eq!(decoded[16].1[(2 * w as usize + 2) * 4 + 3], 255);
                })
            })
            .collect();
        for h in handles {
            h.join().unwrap();
        }
    }

    #[test]
    fn mixed_frame_sizes_and_corrupt_frames_are_tolerated() {
        let dir = tempfile::tempdir().unwrap();
        let p0 = dir.path().join("000.png");
        let p1 = dir.path().join("001.jpg"); // corrupt file
        let p2 = dir.path().join("002.png"); // smaller frame

        write_png_rgb(&p0, 64, 48, &vec![180u8; 64 * 48 * 3]);
        fs::write(&p1, b"not a valid image").unwrap();
        write_png_rgb(&p2, 32, 24, &vec![50u8; 32 * 24 * 3]);

        let paths = vec![
            p0.to_string_lossy().into_owned(),
            p1.to_string_lossy().into_owned(),
            p2.to_string_lossy().into_owned(),
        ];
        let delays = vec![5, 6, 7];
        let mut out = Vec::new();
        let mut cb = TestCallbacks::new();
        encode_frames_to_gif(&paths, &delays, 0, &mut out, &mut cb).unwrap();

        let (dw, dh, decoded) = decode_gif_all_frames(&out);
        assert_eq!((dw, dh), (64, 48));
        assert_eq!(decoded.len(), 2);
        assert_eq!(decoded[0].0, 5);
        assert_eq!(decoded[1].0, 7);
        assert!(cb.fallback_calls >= 1);
    }

    #[test]
    fn cancellation_aborts_promptly() {
        let dir = tempfile::tempdir().unwrap();
        let mut paths = Vec::new();
        let rgb = vec![100u8; 32 * 32 * 3];
        for f in 0..30 {
            let p = dir.path().join(format!("{f:06}.png"));
            write_png_rgb(&p, 32, 32, &rgb);
            paths.push(p.to_string_lossy().into_owned());
        }
        let delays = vec![4; 30];
        let mut out = Vec::new();
        let mut cb = TestCallbacks::new();
        cb.cancel_at = Some(25);
        let res = encode_frames_to_gif(&paths, &delays, 0, &mut out, &mut cb);
        assert!(matches!(res, Err(EncodeError::Cancelled)));
        assert!(cb.progress_history.len() < 30);
    }

    #[test]
    fn fallback_decoder_handles_unknown_format() {
        let dir = tempfile::tempdir().unwrap();
        let p0 = dir.path().join("000.webp");
        fs::write(&p0, b"RIFF0000WEBPfake").unwrap();

        let mut cb = TestCallbacks::new();
        cb.fallback_frame = Some(DecodedFrame {
            width: 16,
            height: 16,
            rgb: vec![200u8; 16 * 16 * 3],
            alpha: None,
        });
        let paths = vec![p0.to_string_lossy().into_owned()];
        let delays = vec![10];
        let mut out = Vec::new();
        encode_frames_to_gif(&paths, &delays, 0, &mut out, &mut cb).unwrap();

        let (dw, dh, decoded) = decode_gif_all_frames(&out);
        assert_eq!((dw, dh), (16, 16));
        assert_eq!(decoded.len(), 1);
        assert!(cb.fallback_calls >= 1);
    }

    fn write_jpeg_rgb(path: &Path, width: u16, height: u16, rgb: &[u8]) {
        let encoder = jpeg_encoder::Encoder::new_file(path, 92).unwrap();
        encoder
            .encode(rgb, width, height, jpeg_encoder::ColorType::Rgb)
            .unwrap();
    }

    #[test]
    fn roundtrip_jpeg_ugoira_frames_native_zune_jpeg() {
        let dir = tempfile::tempdir().unwrap();
        let w = 160u16;
        let h = 120u16;
        let mut paths = Vec::new();
        for f in 0..8u16 {
            let mut rgb = vec![0u8; (w as usize) * (h as usize) * 3];
            for y in 0..h {
                for x in 0..w {
                    let off = ((y as usize) * (w as usize) + (x as usize)) * 3;
                    let moving = x >= 20 + f * 10 && x < 50 + f * 10 && y >= 30 && y < 80;
                    if moving {
                        rgb[off] = 245;
                        rgb[off + 1] = 180;
                        rgb[off + 2] = 40;
                    } else {
                        rgb[off] = (40 + (x as u32 * 160 / w as u32)) as u8;
                        rgb[off + 1] = (60 + (y as u32 * 140 / h as u32)) as u8;
                        rgb[off + 2] = 210;
                    }
                }
            }
            let p = dir.path().join(format!("{f:06}.jpg"));
            write_jpeg_rgb(&p, w, h, &rgb);
            paths.push(p.to_string_lossy().into_owned());
        }
        let delays = vec![4; 8];
        let mut out = Vec::new();
        let mut cb = TestCallbacks::new();
        encode_frames_to_gif(&paths, &delays, 0, &mut out, &mut cb).unwrap();
        assert_eq!(cb.fallback_calls, 0, "native zune-jpeg should decode standard JPEGs");
        let (dw, dh, decoded) = decode_gif_all_frames(&out);
        assert_eq!((dw, dh), (w, h));
        assert_eq!(decoded.len(), 8);
    }

    #[test]
    fn perf_smoke_600x600_60_frames() {
        let dir = tempfile::tempdir().unwrap();
        let w = 600u32;
        let h = 600u32;
        let mut paths = Vec::new();
        let mut base = vec![0u8; (w * h * 3) as usize];
        for y in 0..h {
            for x in 0..w {
                let off = ((y * w + x) * 3) as usize;
                base[off] = (x * 255 / w) as u8;
                base[off + 1] = (y * 255 / h) as u8;
                base[off + 2] = 160;
            }
        }
        for f in 0..60u32 {
            let mut rgb = base.clone();
            let bx = (f * 7) % (w - 80);
            let by = (f * 5) % (h - 80);
            for y in by..(by + 80) {
                for x in bx..(bx + 80) {
                    let off = ((y * w + x) * 3) as usize;
                    rgb[off] = 240;
                    rgb[off + 1] = 80;
                    rgb[off + 2] = 110;
                }
            }
            let p = dir.path().join(format!("{f:06}.png"));
            write_png_rgb(&p, w, h, &rgb);
            paths.push(p.to_string_lossy().into_owned());
        }
        let delays = vec![2; 60];
        let mut out = Vec::new();
        let mut cb = TestCallbacks::new();
        let t0 = Instant::now();
        encode_frames_to_gif(&paths, &delays, 0, &mut out, &mut cb).unwrap();
        let elapsed = t0.elapsed();
        eprintln!(
            "perf_smoke 600x600 x 60 frames: {:?} ({:.1} ms/frame), size={} KB",
            elapsed,
            elapsed.as_secs_f64() * 1000.0 / 60.0,
            out.len() / 1024
        );
        let (_, _, decoded) = decode_gif_all_frames(&out);
        assert_eq!(decoded.len(), 60);
    }
}
