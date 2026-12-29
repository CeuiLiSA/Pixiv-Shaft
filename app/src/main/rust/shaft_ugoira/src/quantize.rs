use std::sync::atomic::{AtomicU16, Ordering};

/// Maximum non-transparent palette colors. Index `transparent_idx` (<= 255) is reserved
/// for inter-frame delta transparency and source alpha transparency.
pub const MAX_OPAQUE_COLORS: usize = 255;

/// 3D histogram grid side for Xiaolin Wu's quantizer (5 bits per channel + 1 sentinel).
const HIST_SIDE: usize = 33;
const HIST_LEN: usize = HIST_SIDE * HIST_SIDE * HIST_SIDE;

/// 6-bit per channel lazy nearest-color cache: 64^3 = 262,144 entries (512 KB).
/// Lock-free (`AtomicU16` with `Relaxed` ordering) so all rayon workers share the cache
/// with zero contention; 0 = uncomputed, `(idx + 1)` = cached palette index.
const LUT_BITS: usize = 6;
const LUT_SIDE: usize = 1 << LUT_BITS;
const LUT_LEN: usize = LUT_SIDE * LUT_SIDE * LUT_SIDE;

/// Zero-mean 4x4 Bayer matrix in range [-15, +15] (step 2).
/// Deterministic and purely spatial: motionless pixels quantize identically across frames
/// (zero temporal flicker / palette shimmer, high inter-frame delta compression).
const BAYER_4X4: [[i32; 4]; 4] = [
    [-15, 1, -11, 5],
    [9, -7, 13, -3],
    [-9, 7, -13, 3],
    [15, -1, 11, -5],
];

/// Max channel error below which pixels skip dithering altogether so flat-colored
/// anime/illustration areas and crisp line-art remain completely noise-free.
const DITHER_DEADZONE: i32 = 4;
/// Upper bound on adaptive dither amplitude (in 0..255 channel units) to prevent grainy speckles.
const DITHER_MAX_AMP: i32 = 18;

#[inline]
fn hist_index(r: usize, g: usize, b: usize) -> usize {
    (r * HIST_SIDE + g) * HIST_SIDE + b
}

/// Accumulates sampled RGB pixels into a 33^3 moment table for Xiaolin Wu's
/// variance-minimizing color quantizer.
pub struct WuHistogram {
    wt: Vec<i64>,
    mr: Vec<i64>,
    mg: Vec<i64>,
    mb: Vec<i64>,
    m2: Vec<f64>,
}

impl WuHistogram {
    pub fn new() -> Self {
        Self {
            wt: vec![0; HIST_LEN],
            mr: vec![0; HIST_LEN],
            mg: vec![0; HIST_LEN],
            mb: vec![0; HIST_LEN],
            m2: vec![0.0; HIST_LEN],
        }
    }

    /// Samples up to `budget` visible pixels from a frame using a large prime stride
    /// (`104_729`, coprime with normal image pixel counts) to avoid column-aligned aliasing.
    pub fn add_sampled_frame(&mut self, rgb: &[u8], alpha: Option<&[u8]>, budget: usize) {
        let pixel_count = rgb.len() / 3;
        if pixel_count == 0 || budget == 0 {
            return;
        }
        const STRIDE_PRIMARY: usize = 104_729;
        const STRIDE_ALT: usize = 104_723;
        let stride = if pixel_count % STRIDE_PRIMARY != 0 {
            STRIDE_PRIMARY
        } else {
            STRIDE_ALT
        };
        let take = budget.min(pixel_count);
        let use_stride = take < pixel_count;

        for i in 0..take {
            let p = if use_stride {
                (i.wrapping_mul(stride)) % pixel_count
            } else {
                i
            };
            if let Some(a) = alpha {
                if a[p] < 128 {
                    continue;
                }
            }
            let off = p * 3;
            let r = rgb[off] as usize;
            let g = rgb[off + 1] as usize;
            let b = rgb[off + 2] as usize;
            let idx = hist_index((r >> 3) + 1, (g >> 3) + 1, (b >> 3) + 1);
            self.wt[idx] += 1;
            self.mr[idx] += r as i64;
            self.mg[idx] += g as i64;
            self.mb[idx] += b as i64;
            let rf = r as f64;
            let gf = g as f64;
            let bf = b as f64;
            self.m2[idx] += rf * rf + gf * gf + bf * bf;
        }
    }

    pub fn build_palette(mut self, max_colors: usize) -> Palette {
        let limit = max_colors.clamp(1, MAX_OPAQUE_COLORS);
        self.compute_moments();

        let total_wt = self.wt[hist_index(32, 32, 32)];
        if total_wt <= 0 {
            return Palette::from_colors(vec![[0, 0, 0]]);
        }

        let mut cubes = vec![ColorBox::default(); limit];
        cubes[0] = ColorBox {
            r0: 0,
            r1: 32,
            g0: 0,
            g1: 32,
            b0: 0,
            b1: 32,
            vol: 0,
        };
        let mut vv = vec![0.0f64; limit];
        let mut next = 0usize;
        let mut n_cubes = 1usize;

        while n_cubes < limit {
            let (left, right) = cubes.split_at_mut(n_cubes);
            let target = &mut left[next];
            let new_box = &mut right[0];
            if self.cut(target, new_box) {
                vv[next] = if target.vol > 1 {
                    self.variance(target)
                } else {
                    0.0
                };
                vv[n_cubes] = if new_box.vol > 1 {
                    self.variance(new_box)
                } else {
                    0.0
                };
                n_cubes += 1;
            } else {
                vv[next] = 0.0;
            }

            let mut best_idx = 0usize;
            let mut max_var = vv[0];
            for k in 1..n_cubes {
                if vv[k] > max_var {
                    max_var = vv[k];
                    best_idx = k;
                }
            }
            if max_var <= 0.0 {
                break;
            }
            next = best_idx;
        }

        let mut colors = Vec::with_capacity(n_cubes);
        for cube in &cubes[..n_cubes] {
            let weight = self.volume_i64(cube, &self.wt);
            if weight > 0 {
                let r = ((self.volume_i64(cube, &self.mr) + weight / 2) / weight).clamp(0, 255) as u8;
                let g = ((self.volume_i64(cube, &self.mg) + weight / 2) / weight).clamp(0, 255) as u8;
                let b = ((self.volume_i64(cube, &self.mb) + weight / 2) / weight).clamp(0, 255) as u8;
                let rgb = [r, g, b];
                if !colors.contains(&rgb) {
                    colors.push(rgb);
                }
            }
        }
        if colors.is_empty() {
            colors.push([0, 0, 0]);
        }
        Palette::from_colors(colors)
    }

    fn compute_moments(&mut self) {
        let mut area = [0i64; HIST_SIDE];
        let mut area_r = [0i64; HIST_SIDE];
        let mut area_g = [0i64; HIST_SIDE];
        let mut area_b = [0i64; HIST_SIDE];
        let mut area_2 = [0.0f64; HIST_SIDE];

        for r in 1..HIST_SIDE {
            area.fill(0);
            area_r.fill(0);
            area_g.fill(0);
            area_b.fill(0);
            area_2.fill(0.0);

            for g in 1..HIST_SIDE {
                let mut line = 0i64;
                let mut line_r = 0i64;
                let mut line_g = 0i64;
                let mut line_b = 0i64;
                let mut line_2 = 0.0f64;

                for b in 1..HIST_SIDE {
                    let idx = hist_index(r, g, b);
                    let prev_r = hist_index(r - 1, g, b);

                    line += self.wt[idx];
                    line_r += self.mr[idx];
                    line_g += self.mg[idx];
                    line_b += self.mb[idx];
                    line_2 += self.m2[idx];

                    area[b] += line;
                    area_r[b] += line_r;
                    area_g[b] += line_g;
                    area_b[b] += line_b;
                    area_2[b] += line_2;

                    self.wt[idx] = self.wt[prev_r] + area[b];
                    self.mr[idx] = self.mr[prev_r] + area_r[b];
                    self.mg[idx] = self.mg[prev_r] + area_g[b];
                    self.mb[idx] = self.mb[prev_r] + area_b[b];
                    self.m2[idx] = self.m2[prev_r] + area_2[b];
                }
            }
        }
    }

    #[inline]
    fn volume_i64(&self, c: &ColorBox, mmt: &[i64]) -> i64 {
        mmt[hist_index(c.r1, c.g1, c.b1)]
            - mmt[hist_index(c.r1, c.g1, c.b0)]
            - mmt[hist_index(c.r1, c.g0, c.b1)]
            + mmt[hist_index(c.r1, c.g0, c.b0)]
            - mmt[hist_index(c.r0, c.g1, c.b1)]
            + mmt[hist_index(c.r0, c.g1, c.b0)]
            + mmt[hist_index(c.r0, c.g0, c.b1)]
            - mmt[hist_index(c.r0, c.g0, c.b0)]
    }

    #[inline]
    fn volume_f64(&self, c: &ColorBox, mmt: &[f64]) -> f64 {
        mmt[hist_index(c.r1, c.g1, c.b1)]
            - mmt[hist_index(c.r1, c.g1, c.b0)]
            - mmt[hist_index(c.r1, c.g0, c.b1)]
            + mmt[hist_index(c.r1, c.g0, c.b0)]
            - mmt[hist_index(c.r0, c.g1, c.b1)]
            + mmt[hist_index(c.r0, c.g1, c.b0)]
            + mmt[hist_index(c.r0, c.g0, c.b1)]
            - mmt[hist_index(c.r0, c.g0, c.b0)]
    }

    #[inline]
    fn bottom(&self, c: &ColorBox, dir: Axis, mmt: &[i64]) -> i64 {
        match dir {
            Axis::Red => {
                -mmt[hist_index(c.r0, c.g1, c.b1)]
                    + mmt[hist_index(c.r0, c.g1, c.b0)]
                    + mmt[hist_index(c.r0, c.g0, c.b1)]
                    - mmt[hist_index(c.r0, c.g0, c.b0)]
            }
            Axis::Green => {
                -mmt[hist_index(c.r1, c.g0, c.b1)]
                    + mmt[hist_index(c.r1, c.g0, c.b0)]
                    + mmt[hist_index(c.r0, c.g0, c.b1)]
                    - mmt[hist_index(c.r0, c.g0, c.b0)]
            }
            Axis::Blue => {
                -mmt[hist_index(c.r1, c.g1, c.b0)]
                    + mmt[hist_index(c.r1, c.g0, c.b0)]
                    + mmt[hist_index(c.r0, c.g1, c.b0)]
                    - mmt[hist_index(c.r0, c.g0, c.b0)]
            }
        }
    }

    #[inline]
    fn top(&self, c: &ColorBox, dir: Axis, pos: usize, mmt: &[i64]) -> i64 {
        match dir {
            Axis::Red => {
                mmt[hist_index(pos, c.g1, c.b1)]
                    - mmt[hist_index(pos, c.g1, c.b0)]
                    - mmt[hist_index(pos, c.g0, c.b1)]
                    + mmt[hist_index(pos, c.g0, c.b0)]
            }
            Axis::Green => {
                mmt[hist_index(c.r1, pos, c.b1)]
                    - mmt[hist_index(c.r1, pos, c.b0)]
                    - mmt[hist_index(c.r0, pos, c.b1)]
                    + mmt[hist_index(c.r0, pos, c.b0)]
            }
            Axis::Blue => {
                mmt[hist_index(c.r1, c.g1, pos)]
                    - mmt[hist_index(c.r1, c.g0, pos)]
                    - mmt[hist_index(c.r0, c.g1, pos)]
                    + mmt[hist_index(c.r0, c.g0, pos)]
            }
        }
    }

    fn variance(&self, c: &ColorBox) -> f64 {
        let wt = self.volume_i64(c, &self.wt) as f64;
        if wt <= 0.0 {
            return 0.0;
        }
        let dr = self.volume_i64(c, &self.mr) as f64;
        let dg = self.volume_i64(c, &self.mg) as f64;
        let db = self.volume_i64(c, &self.mb) as f64;
        let xx = self.volume_f64(c, &self.m2);
        xx - (dr * dr + dg * dg + db * db) / wt
    }

    #[allow(clippy::too_many_arguments)]
    fn maximize(
        &self,
        c: &ColorBox,
        dir: Axis,
        first: usize,
        last: usize,
        whole_r: i64,
        whole_g: i64,
        whole_b: i64,
        whole_w: i64,
    ) -> (f64, Option<usize>) {
        let base_r = self.bottom(c, dir, &self.mr);
        let base_g = self.bottom(c, dir, &self.mg);
        let base_b = self.bottom(c, dir, &self.mb);
        let base_w = self.bottom(c, dir, &self.wt);

        let mut max = 0.0f64;
        let mut cut = None;

        for i in first..last {
            let half_r = base_r + self.top(c, dir, i, &self.mr);
            let half_g = base_g + self.top(c, dir, i, &self.mg);
            let half_b = base_b + self.top(c, dir, i, &self.mb);
            let half_w = base_w + self.top(c, dir, i, &self.wt);
            if half_w == 0 {
                continue;
            }
            let rem_w = whole_w - half_w;
            if rem_w == 0 {
                continue;
            }

            let hr = half_r as f64;
            let hg = half_g as f64;
            let hb = half_b as f64;
            let mut temp = (hr * hr + hg * hg + hb * hb) / (half_w as f64);

            let rr = (whole_r - half_r) as f64;
            let rg = (whole_g - half_g) as f64;
            let rb = (whole_b - half_b) as f64;
            temp += (rr * rr + rg * rg + rb * rb) / (rem_w as f64);

            if temp > max {
                max = temp;
                cut = Some(i);
            }
        }
        (max, cut)
    }

    fn cut(&self, set1: &mut ColorBox, set2: &mut ColorBox) -> bool {
        let whole_r = self.volume_i64(set1, &self.mr);
        let whole_g = self.volume_i64(set1, &self.mg);
        let whole_b = self.volume_i64(set1, &self.mb);
        let whole_w = self.volume_i64(set1, &self.wt);

        let (max_r, cut_r) = self.maximize(
            set1,
            Axis::Red,
            set1.r0 + 1,
            set1.r1,
            whole_r,
            whole_g,
            whole_b,
            whole_w,
        );
        let (max_g, cut_g) = self.maximize(
            set1,
            Axis::Green,
            set1.g0 + 1,
            set1.g1,
            whole_r,
            whole_g,
            whole_b,
            whole_w,
        );
        let (max_b, cut_b) = self.maximize(
            set1,
            Axis::Blue,
            set1.b0 + 1,
            set1.b1,
            whole_r,
            whole_g,
            whole_b,
            whole_w,
        );

        let (dir, cut_pos) = if max_r >= max_g && max_r >= max_b {
            match cut_r {
                Some(c) => (Axis::Red, c),
                None => return false,
            }
        } else if max_g >= max_r && max_g >= max_b {
            match cut_g {
                Some(c) => (Axis::Green, c),
                None => return false,
            }
        } else {
            match cut_b {
                Some(c) => (Axis::Blue, c),
                None => return false,
            }
        };

        set2.r1 = set1.r1;
        set2.g1 = set1.g1;
        set2.b1 = set1.b1;

        match dir {
            Axis::Red => {
                set2.r0 = cut_pos;
                set1.r1 = cut_pos;
                set2.g0 = set1.g0;
                set2.b0 = set1.b0;
            }
            Axis::Green => {
                set2.g0 = cut_pos;
                set1.g1 = cut_pos;
                set2.r0 = set1.r0;
                set2.b0 = set1.b0;
            }
            Axis::Blue => {
                set2.b0 = cut_pos;
                set1.b1 = cut_pos;
                set2.r0 = set1.r0;
                set2.g0 = set1.g0;
            }
        }

        set1.vol = (set1.r1 - set1.r0) * (set1.g1 - set1.g0) * (set1.b1 - set1.b0);
        set2.vol = (set2.r1 - set2.r0) * (set2.g1 - set2.g0) * (set2.b1 - set2.b0);
        true
    }
}

#[derive(Clone, Copy, Default)]
struct ColorBox {
    r0: usize,
    r1: usize,
    g0: usize,
    g1: usize,
    b0: usize,
    b1: usize,
    vol: usize,
}

#[derive(Clone, Copy)]
enum Axis {
    Red,
    Green,
    Blue,
}

/// Global GIF palette with a reserved transparency slot and lock-free 6-bit RGB lookup cache.
pub struct Palette {
    colors: Vec<[u8; 3]>,
    pr: [i32; 256],
    pg: [i32; 256],
    pb: [i32; 256],
    pub transparent_idx: u8,
    pub table_bits: u8,
    lut: Box<[AtomicU16]>,
}

impl Palette {
    pub fn from_colors(mut colors: Vec<[u8; 3]>) -> Self {
        if colors.is_empty() {
            colors.push([0, 0, 0]);
        }
        if colors.len() > MAX_OPAQUE_COLORS {
            colors.truncate(MAX_OPAQUE_COLORS);
        }
        let n = colors.len();
        let transparent_idx = n as u8; // 1..=255
        let total_entries = n + 1; // 2..=256
        let table_bits = (total_entries as u32)
            .next_power_of_two()
            .trailing_zeros()
            .clamp(1, 8) as u8;

        let mut pr = [0i32; 256];
        let mut pg = [0i32; 256];
        let mut pb = [0i32; 256];
        for (i, &[r, g, b]) in colors.iter().enumerate() {
            pr[i] = r as i32;
            pg[i] = g as i32;
            pb[i] = b as i32;
        }

        let mut lut_vec = Vec::with_capacity(LUT_LEN);
        lut_vec.resize_with(LUT_LEN, || AtomicU16::new(0));

        Self {
            colors,
            pr,
            pg,
            pb,
            transparent_idx,
            table_bits,
            lut: lut_vec.into_boxed_slice(),
        }
    }

    pub fn table_size(&self) -> usize {
        1usize << self.table_bits
    }

    /// GIF LZW minimum code size is required by spec to be in 2..=8.
    pub fn min_code_size(&self) -> u8 {
        self.table_bits.max(2)
    }

    /// Builds the packed RGB global color table bytes (3 * table_size bytes).
    pub fn to_gct_bytes(&self) -> Vec<u8> {
        let mut out = vec![0u8; self.table_size() * 3];
        for (i, &[r, g, b]) in self.colors.iter().enumerate() {
            out[i * 3] = r;
            out[i * 3 + 1] = g;
            out[i * 3 + 2] = b;
        }
        out
    }

    #[inline]
    pub fn color(&self, idx: u8) -> [u8; 3] {
        self.colors[idx as usize]
    }

    /// Fast perceptual nearest palette index lookup via 6-bit lazy atomic LUT.
    #[inline]
    pub fn nearest(&self, r: u8, g: u8, b: u8) -> u8 {
        let r6 = (r as usize) >> 2;
        let g6 = (g as usize) >> 2;
        let b6 = (b as usize) >> 2;
        let key = (r6 << 12) | (g6 << 6) | b6;
        let cached = self.lut[key].load(Ordering::Relaxed);
        if cached != 0 {
            return (cached - 1) as u8;
        }
        // Map 6-bit bucket endpoints exactly: 0 -> 0 (pure black), 63 -> 255 (pure white).
        let cr = ((r6 * 255 + 31) / 63) as i32;
        let cg = ((g6 * 255 + 31) / 63) as i32;
        let cb = ((b6 * 255 + 31) / 63) as i32;
        let best = self.nearest_exact(cr, cg, cb);
        self.lut[key].store((best as u16) + 1, Ordering::Relaxed);
        best
    }

    /// Perceptually weighted Redmean RGB distance scan (integer arithmetic, auto-vectorizes on NEON).
    #[inline]
    fn nearest_exact(&self, r: i32, g: i32, b: i32) -> u8 {
        let n = self.colors.len();
        let mut best_idx = 0usize;
        let mut best_dist = i64::MAX;
        for i in 0..n {
            let pr = self.pr[i];
            let pg = self.pg[i];
            let pb = self.pb[i];
            let dr = r - pr;
            let dg = g - pg;
            let db = b - pb;
            let r_mean = (r + pr) >> 1;
            let dist = ((512 + r_mean) as i64) * (dr * dr) as i64
                + 1024i64 * (dg * dg) as i64
                + ((767 - r_mean) as i64) * (db * db) as i64;
            if dist < best_dist {
                best_dist = dist;
                best_idx = i;
                if dist == 0 {
                    break;
                }
            }
        }
        best_idx as u8
    }

    /// Maps an entire frame to palette indices using adaptive 4x4 Bayer ordered dithering.
    /// Transparent pixels (`alpha < 128`) map directly to `self.transparent_idx`.
    pub fn map_frame(
        &self,
        width: usize,
        height: usize,
        rgb: &[u8],
        alpha: Option<&[u8]>,
    ) -> Vec<u8> {
        let pixel_count = width * height;
        let mut indices = vec![0u8; pixel_count];
        let trans = self.transparent_idx;

        match alpha {
            None => {
                for y in 0..height {
                    let bayer_row = &BAYER_4X4[y & 3];
                    let row_pix = y * width;
                    for x in 0..width {
                        let p = row_pix + x;
                        let off = p * 3;
                        let r = rgb[off];
                        let g = rgb[off + 1];
                        let b = rgb[off + 2];
                        indices[p] = self.map_pixel_dithered(r, g, b, bayer_row[x & 3]);
                    }
                }
            }
            Some(a) => {
                for y in 0..height {
                    let bayer_row = &BAYER_4X4[y & 3];
                    let row_pix = y * width;
                    for x in 0..width {
                        let p = row_pix + x;
                        if a[p] < 128 {
                            indices[p] = trans;
                            continue;
                        }
                        let off = p * 3;
                        let r = rgb[off];
                        let g = rgb[off + 1];
                        let b = rgb[off + 2];
                        indices[p] = self.map_pixel_dithered(r, g, b, bayer_row[x & 3]);
                    }
                }
            }
        }
        indices
    }

    #[inline]
    fn map_pixel_dithered(&self, r: u8, g: u8, b: u8, bayer: i32) -> u8 {
        let idx0 = self.nearest(r, g, b);
        let c0 = self.color(idx0);
        let er = (r as i32 - c0[0] as i32).abs();
        let eg = (g as i32 - c0[1] as i32).abs();
        let eb = (b as i32 - c0[2] as i32).abs();
        let max_err = er.max(eg).max(eb);
        if max_err <= DITHER_DEADZONE {
            return idx0;
        }
        let amp = max_err.min(DITHER_MAX_AMP);
        let delta = (bayer * amp) >> 4;
        let rd = (r as i32 + delta).clamp(0, 255) as u8;
        let gd = (g as i32 + delta).clamp(0, 255) as u8;
        let bd = (b as i32 + delta).clamp(0, 255) as u8;
        self.nearest(rd, gd, bd)
    }
}
