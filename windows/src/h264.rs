//! Windows Media Foundation H.264 解码（系统自带 CMSH264DecoderMFT，可走 GPU 解码）。
//!
//! 输入：Android MediaCodec 硬件编码器输出的 Annex-B 码流（首帧带 SPS/PPS）。
//! 输出：NV12 帧在解码线程里**一步**完成「按 UI 显示尺寸缩放 + YUV→BGRA」写入复用缓冲，
//! 不再先转一整张全尺寸 RGBA 再在别处做一遍带除法的整数缩放（每帧省掉两次大分配和一次全图像素遍历）。

use anyhow::{Context, Result};
use windows::Win32::Media::MediaFoundation::{
    CMSH264DecoderMFT, IMFMediaBuffer, IMFMediaType, IMFSample, IMFTransform, MFCreateMemoryBuffer,
    MFCreateMediaType, MFCreateSample, MFShutdown, MFStartup, MFSTARTUP_FULL,
    MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, MFT_MESSAGE_NOTIFY_START_OF_STREAM,
    MFT_OUTPUT_DATA_BUFFER, MFT_OUTPUT_STREAM_PROVIDES_SAMPLES, MFMediaType_Video,
    MFVideoFormat_H264, MFVideoFormat_NV12, MF_E_TRANSFORM_NEED_MORE_INPUT,
    MF_E_TRANSFORM_STREAM_CHANGE, MF_MT_DEFAULT_STRIDE, MF_MT_FRAME_SIZE, MF_MT_MAJOR_TYPE,
    MF_LOW_LATENCY, MF_MT_MPEG_SEQUENCE_HEADER, MF_MT_SUBTYPE, MF_VERSION,
};
use windows::Win32::System::Com::{CoCreateInstance, CoInitializeEx, CLSCTX_INPROC_SERVER, COINIT_MULTITHREADED};

/// 从 Annex-B 码流里抽出 SPS(7) + PPS(8)，拼成 MF_MT_MPEG_SEQUENCE_HEADER 需要的格式。
pub fn extract_sequence_header(data: &[u8]) -> Option<Vec<u8>> {
    let nals = split_annexb(data);
    let mut out = Vec::new();
    let mut has_sps = false;
    let mut has_pps = false;
    for nal in nals {
        if nal.is_empty() {
            continue;
        }
        let ty = nal[0] & 0x1f;
        if ty == 7 || ty == 8 {
            if ty == 7 {
                has_sps = true;
            } else {
                has_pps = true;
            }
            out.extend_from_slice(&[0, 0, 0, 1]);
            out.extend_from_slice(nal);
        }
    }
    if has_sps && has_pps {
        Some(out)
    } else {
        None
    }
}

fn split_annexb(data: &[u8]) -> Vec<&[u8]> {
    let mut starts: Vec<(usize, usize)> = Vec::new(); // (start_code_pos, nal_start)
    let mut i = 0;
    while i + 3 <= data.len() {
        if data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1 {
            let sc = i;
            let ns = i + 3;
            starts.push((sc, ns));
            i = ns;
        } else if i + 4 <= data.len()
            && data[i] == 0
            && data[i + 1] == 0
            && data[i + 2] == 0
            && data[i + 3] == 1
        {
            let sc = i;
            let ns = i + 4;
            starts.push((sc, ns));
            i = ns;
        } else {
            i += 1;
        }
    }
    let mut out = Vec::new();
    for (idx, &(sc, ns)) in starts.iter().enumerate() {
        let end = if idx + 1 < starts.len() {
            let mut e = starts[idx + 1].0;
            // 下一个起始码前面的 0 字节归下一个 start code 的 4 字节形式，这里去掉尾随 0
            while e > ns && data[e - 1] == 0 {
                e -= 1;
            }
            e
        } else {
            data.len()
        };
        if end > ns {
            out.push(&data[ns..end]);
        }
        let _ = sc;
    }
    out
}

/// 是否包含 IDR（NAL type 5）关键帧。
pub fn is_keyframe(data: &[u8]) -> bool {
    split_annexb(data).iter().any(|nal| !nal.is_empty() && (nal[0] & 0x1f) == 5)
}

pub struct Decoder {
    transform: IMFTransform,
    out_type: IMFMediaType,
    out_flags: u32,
    out_cb_size: u32,
    width: u32,
    height: u32,
    crop_w: u32,
    crop_h: u32,
    stride: i32,
    ts: i64,
    configured: bool,
    /// 输出复用缓冲：缩放后的 BGRA 像素写在这里，避免每帧新分配 Vec
    scratch: Vec<u8>,
}

impl Decoder {
    pub fn new(width: u32, height: u32) -> Result<Self> {
        unsafe {
            let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
            MFStartup(MF_VERSION, MFSTARTUP_FULL).context("MFStartup")?;
            let transform: IMFTransform =
                CoCreateInstance(&CMSH264DecoderMFT, None, CLSCTX_INPROC_SERVER)
                    .context("create CMSH264DecoderMFT")?;
            if let Ok(attrs) = transform.GetAttributes() {
                let _ = attrs.SetUINT32(&MF_LOW_LATENCY, 1);
            }
            Ok(Self {
                transform,
                out_type: MFCreateMediaType()?,
                out_flags: 0,
                out_cb_size: 0,
                width,
                height,
                crop_w: width,
                crop_h: height,
                stride: width as i32,
                ts: 0,
                configured: false,
                scratch: Vec::new(),
            })
        }
    }

    fn configure(&mut self, seq: Option<&[u8]>) -> Result<()> {
        unsafe {
            let itype = MFCreateMediaType()?;
            itype.SetGUID(&MF_MT_MAJOR_TYPE, &MFMediaType_Video)?;
            itype.SetGUID(&MF_MT_SUBTYPE, &MFVideoFormat_H264)?;
            if let Some(seq) = seq {
                itype.SetBlob(&MF_MT_MPEG_SEQUENCE_HEADER, seq)?;
            }
            self.transform
                .SetInputType(0, &itype, 0)
                .context("SetInputType H264")?;
            self.select_output_type()?;
            self.transform
                .ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0)?;
            self.transform
                .ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0)?;
            self.configured = true;
            Ok(())
        }
    }

    unsafe fn select_output_type(&mut self) -> Result<()> {
        let mut idx = 0u32;
        let mut chosen: Option<IMFMediaType> = None;
        loop {
            match self.transform.GetOutputAvailableType(0, idx) {
                Ok(t) => {
                    let sub = t.GetGUID(&MF_MT_SUBTYPE).unwrap_or_default();
                    if sub == MFVideoFormat_NV12 {
                        chosen = Some(t);
                        break;
                    }
                    idx += 1;
                }
                Err(_) => break,
            }
        }
        let out = chosen.context("H264 解码器没有 NV12 输出类型")?;
        self.transform
            .SetOutputType(0, &out, 0)
            .context("SetOutputType NV12")?;
        let info = self.transform.GetOutputStreamInfo(0)?;
        self.out_flags = info.dwFlags;
        self.out_cb_size = info.cbSize;
        let fs = out.GetUINT64(&MF_MT_FRAME_SIZE).unwrap_or(0);
        let mut w = (fs >> 32) as u32;
        let mut h = (fs & 0xffff_ffff) as u32;
        if w == 0 || h == 0 {
            w = self.width;
            h = self.height;
        }
        self.width = w;
        self.height = h;
        self.stride = out
            .GetUINT32(&MF_MT_DEFAULT_STRIDE)
            .map(|v| v as i32)
            .unwrap_or(w as i32);
        self.out_type = out;
        Ok(())
    }

    /// 按序解码以保持参考帧完整，积压时只转换最后一个实际解出的画面。
    pub fn decode_scaled<F: FnMut(u32, u32, u32, u32, &[u8])>(
        &mut self,
        batch: &[Vec<u8>],
        target_w: u32,
        target_h: u32,
        mut on_frame: F,
    ) -> usize {
        let mut latest = None;
        let mut count = 0;
        for data in batch {
            count += self.decode(data, &mut latest);
        }
        if let Some(sample) = latest {
            let dims = unsafe { self.sample_to_scaled(&sample, target_w, target_h) };
            if let Some((sw, sh, dw, dh)) = dims {
                on_frame(sw, sh, dw, dh, &self.scratch);
            }
        }
        count
    }

    fn decode(&mut self, data: &[u8], latest: &mut Option<IMFSample>) -> usize {
        let mut count = 0;
        if data.is_empty() {
            return 0;
        }
        if !self.configured {
            let seq = extract_sequence_header(data);
            if let Err(e) = self.configure(seq.as_deref()) {
                eprintln!("[mirror] h264 configure failed: {e:#}");
                return 0;
            }
        }
        unsafe {
            let sample = match MFCreateSample() {
                Ok(s) => s,
                Err(_) => return 0,
            };
            let buf = match MFCreateMemoryBuffer(data.len() as u32) {
                Ok(b) => b,
                Err(_) => return 0,
            };
            let mut ptr: *mut u8 = std::ptr::null_mut();
            if buf.Lock(&mut ptr, None, None).is_err() {
                return 0;
            }
            std::ptr::copy_nonoverlapping(data.as_ptr(), ptr, data.len());
            let _ = buf.Unlock();
            let _ = buf.SetCurrentLength(data.len() as u32);
            let _ = sample.AddBuffer(&buf);
            self.ts += 166_666; // ~60fps ticks，解码器只要求单调递增
            let _ = sample.SetSampleTime(self.ts);
            let _ = sample.SetSampleDuration(166_666);
            if self.transform.ProcessInput(0, &sample, 0).is_err() {
                // 输入被拒收（例如缺 SPS/PPS）：等下一个关键帧
                return 0;
            }
            loop {
                let provide = (self.out_flags & (MFT_OUTPUT_STREAM_PROVIDES_SAMPLES.0 as u32)) != 0;
                let mut out_buf = MFT_OUTPUT_DATA_BUFFER::default();
                if !provide {
                    let os = match MFCreateSample() {
                        Ok(s) => s,
                        Err(_) => break,
                    };
                    let need = self
                        .out_cb_size
                        .max(self.width * self.height * 3 / 2 + 4096);
                    let ob = match MFCreateMemoryBuffer(need) {
                        Ok(b) => b,
                        Err(_) => break,
                    };
                    let _ = os.AddBuffer(&ob);
                    out_buf.pSample = std::mem::ManuallyDrop::new(Some(os));
                }
                let mut status = 0u32;
                let mut arr = [out_buf];
                let res = self.transform.ProcessOutput(0, &mut arr, &mut status);
                let got = std::mem::ManuallyDrop::take(&mut arr[0].pSample);
                std::mem::ManuallyDrop::drop(&mut arr[0].pEvents);
                if let Err(e) = res {
                    let code = e.code();
                    if code == MF_E_TRANSFORM_NEED_MORE_INPUT {
                        break;
                    }
                    if code == MF_E_TRANSFORM_STREAM_CHANGE {
                        *latest = None;
                        if let Err(ce) = self.select_output_type() {
                            eprintln!("[mirror] h264 stream change failed: {ce:#}");
                            break;
                        }
                        continue;
                    }
                    eprintln!("[mirror] h264 decode error: {:#x}", code.0);
                    break;
                }
                if let Some(s) = got {
                    *latest = Some(s);
                    count += 1;
                } else {
                    break;
                }
            }
        }
        count
    }

    /// 把锁住的 NV12 输出一步缩放+转成 BGRA 写进 `scratch`。
    unsafe fn sample_to_scaled(
        &mut self,
        sample: &IMFSample,
        target_w: u32,
        target_h: u32,
    ) -> Option<(u32, u32, u32, u32)> {
        let buf: IMFMediaBuffer = sample.ConvertToContiguousBuffer().ok()?;
        let mut ptr: *mut u8 = std::ptr::null_mut();
        let mut len: u32 = 0;
        buf.Lock(&mut ptr, None, Some(&mut len)).ok()?;
        if ptr.is_null() || len == 0 {
            let _ = buf.Unlock();
            return None;
        }
        // 解码器输出尺寸可能被宏块对齐放大（如 1088），按 START 协商尺寸裁掉右侧/底部补零列（否则是绿边）
        let out_w = self.width.min(self.crop_w).max(1) as usize;
        let out_h = self.height.min(self.crop_h).max(1) as usize;
        let full_w = self.width as usize;
        let full_h = self.height as usize;
        let stride_signed = self.stride;
        let stride = if stride_signed > 0 {
            stride_signed as usize
        } else {
            (-stride_signed) as usize
        }
        .max(full_w);
        let data = std::slice::from_raw_parts(ptr, len as usize);
        let res = nv12_to_bgra_scaled(
            data,
            stride,
            stride_signed < 0,
            out_w,
            out_h,
            full_h,
            target_w,
            target_h,
            &mut self.scratch,
        );
        let _ = buf.Unlock();
        res
    }
}

/// 用整数表示一个目标像素在源图上覆盖的区间。首尾按实际覆盖长度计权，
/// 中间完整像素的权重为 dst，整个区间的权重和为 src。
struct Span {
    first: usize,
    last: usize,
    left: u32,
    right: u32,
    uv: usize,
}

fn span(i: usize, src: usize, dst: usize) -> Span {
    let start = i * src;
    let end = start + src;
    let first = start / dst;
    let last = (end - 1) / dst;
    Span {
        first,
        last,
        left: ((first + 1) * dst - start) as u32,
        right: (end - last * dst) as u32,
        uv: (start + end) / (4 * dst),
    }
}

/// 对 Y 分量做面积加权缩小，UV 取覆盖区域中心。按行合并缩放与 BT.601 转色。
fn nv12_to_bgra_scaled(
    data: &[u8],
    stride: usize,
    flipped: bool,
    src_w: usize,
    src_h: usize,
    full_h: usize,
    target_w: u32,
    target_h: u32,
    out: &mut Vec<u8>,
) -> Option<(u32, u32, u32, u32)> {
    if !(1..=4096).contains(&src_w) || !(1..=4096).contains(&src_h)
        || src_h > full_h || stride < src_w.next_multiple_of(2)
    {
        return None;
    }
    let uv_off = stride.checked_mul(full_h)?;
    let uv_h = full_h.div_ceil(2);
    if data.len() < uv_off.checked_add(stride.checked_mul(uv_h)?)? {
        return None;
    }
    let (dw, dh) = if (16..=4096).contains(&target_w) && (16..=4096).contains(&target_h) {
        ((target_w as usize).min(src_w), (target_h as usize).min(src_h))
    } else {
        (src_w, src_h)
    };
    out.resize(dw * dh * 4, 0);
    let row = |y: usize| {
        let offset = if flipped { full_h - 1 - y } else { y } * stride;
        &data[offset..offset + src_w]
    };
    let exact = (src_w, src_h) == (dw, dh);
    let half = (src_w, src_h) == (2 * dw, 2 * dh);
    let mut columns = Vec::new();
    let mut vertical = Vec::new();
    if !exact && !half {
        columns.extend((0..dw).map(|x| span(x, src_w, dw)));
        vertical.resize(src_w, 0u32);
    }
    // 亮度加权和最多 255 * 4096²，可用 u32 累加，再用定点倒数归一化。
    let norm = (1u64 << 40).div_ceil((src_w * src_h) as u64);
    for (y, dst) in out.chunks_exact_mut(dw * 4).enumerate() {
        let rows = span(y, src_h, dh);
        let uv_y = if flipped { uv_h - 1 - rows.uv } else { rows.uv };
        let uv_start = uv_off + uv_y * stride;
        let uv = &data[uv_start..uv_start + stride];
        let top = row(rows.first);
        if exact {
            for (x, pixel) in dst.chunks_exact_mut(4).enumerate() {
                write_bgra(pixel, top[x] as i32, uv, x & !1);
            }
        } else if half {
            let bottom = row(rows.last);
            for (x, pixel) in dst.chunks_exact_mut(4).enumerate() {
                let i = x * 2;
                let sum = top[i] as i32 + top[i + 1] as i32
                    + bottom[i] as i32 + bottom[i + 1] as i32;
                write_bgra(pixel, (sum + 2) >> 2, uv, i);
            }
        } else {
            // 先纵向加权一行，横向相邻的像素可复用同一列的结果。
            for (sum, &luma) in vertical.iter_mut().zip(top) {
                *sum = luma as u32 * rows.left;
            }
            for sy in rows.first + 1..=rows.last {
                let weight = if sy == rows.last { rows.right } else { dh as u32 };
                for (sum, &luma) in vertical.iter_mut().zip(row(sy)) {
                    *sum += luma as u32 * weight;
                }
            }
            for (pixel, col) in dst.chunks_exact_mut(4).zip(&columns) {
                let mut sum = vertical[col.first] * col.left;
                if col.first != col.last {
                    sum += vertical[col.last] * col.right;
                    for &v in &vertical[col.first + 1..col.last] {
                        sum += v * dw as u32;
                    }
                }
                let luma = ((sum as u64 * norm + (1 << 39)) >> 40) as i32;
                write_bgra(pixel, luma, uv, col.uv * 2);
            }
        }
    }
    Some((src_w as u32, src_h as u32, dw as u32, dh as u32))
}

#[inline(always)]
fn write_bgra(pixel: &mut [u8], yv: i32, uv: &[u8], uv_x: usize) {
    let u = uv[uv_x] as i32 - 128;
    let v = uv[uv_x + 1] as i32 - 128;
    let y298 = 298 * (yv - 16).max(0);
    let r = (y298 + 409 * v + 128) >> 8;
    let g = (y298 - 100 * u - 208 * v + 128) >> 8;
    let b = (y298 + 516 * u + 128) >> 8;
    pixel[0] = b.clamp(0, 255) as u8;
    pixel[1] = g.clamp(0, 255) as u8;
    pixel[2] = r.clamp(0, 255) as u8;
    pixel[3] = 255;
}

impl Drop for Decoder {
    fn drop(&mut self) {
        unsafe {
            let _ = MFShutdown();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn make_nv12(w: usize, h: usize, y: u8, u: u8, v: u8) -> Vec<u8> {
        let mut buf = vec![y; w * h];
        buf.extend(std::iter::repeat(u).take(w * h / 4));
        buf.extend(std::iter::repeat(v).take(w * h / 4));
        buf
    }

    #[test]
    fn nv12_scaled_basic_colors() {
        // 64x32 纯白 → 缩到 32x16 仍是白色（BGRA）
        let white = make_nv12(64, 32, 235, 128, 128);
        let mut out = Vec::new();
        let (sw, sh, dw, dh) =
            nv12_to_bgra_scaled(&white, 64, false, 64, 32, 32, 32, 16, &mut out).unwrap();
        assert_eq!((sw, sh, dw, dh), (64, 32, 32, 16));
        assert_eq!(out.len(), 32 * 16 * 4);
        for px in out.chunks_exact(4) {
            assert_eq!(&px[..3], &[255, 255, 255]);
            assert_eq!(px[3], 255);
        }
        // 纯黑（limited range Y=16）
        let black = make_nv12(64, 32, 16, 128, 128);
        nv12_to_bgra_scaled(&black, 64, false, 64, 32, 32, 32, 16, &mut out).unwrap();
        for px in out.chunks_exact(4) {
            assert_eq!(&px[..3], &[0, 0, 0]);
        }
    }

    #[test]
    fn fractional_scale_preserves_thin_strokes() {
        // 20 → 16 时，首个输出像素覆盖 1 个白像素和 1/4 个黑像素。
        let mut frame = make_nv12(20, 20, 16, 128, 128);
        for row in frame[..400].chunks_exact_mut(20) {
            row[0] = 235;
        }
        let mut out = Vec::new();
        nv12_to_bgra_scaled(&frame, 20, false, 20, 20, 20, 16, 16, &mut out).unwrap();
        for row in out.chunks_exact(16 * 4) {
            assert_eq!(&row[..8], &[204, 204, 204, 255, 0, 0, 0, 255]);
        }
    }

    #[test]
    fn half_scale_respects_stride_crop_and_flipped_rows() {
        let mut frame = make_nv12(48, 48, 16, 128, 128);
        frame[47 * 48..47 * 48 + 32].fill(235);
        let mut out = Vec::new();
        nv12_to_bgra_scaled(&frame, 48, true, 32, 32, 48, 16, 16, &mut out).unwrap();
        assert_eq!(&out[..4], &[128, 128, 128, 255]);
        assert_eq!(&out[64..68], &[0, 0, 0, 255]);
    }

    #[test]
    #[ignore]
    fn bench_nv12_scaled() {
        // cargo test --release -p clipbridge bench_nv12_scaled -- --ignored --nocapture
        let (sw, sh) = (720usize, 1600usize);
        let nv12 = vec![128u8; sw * sh + sw * (sh / 2)];
        let mut out = Vec::new();
        nv12_to_bgra_scaled(&nv12, sw, false, sw, sh, sh, 360, 800, &mut out).unwrap();
        let n = 100;
        let t = std::time::Instant::now();
        for _ in 0..n {
            nv12_to_bgra_scaled(&nv12, sw, false, sw, sh, sh, 360, 800, &mut out).unwrap();
        }
        let secs = t.elapsed().as_secs_f64();
        println!(
            "720x1600 -> 360x800 BGRA: {:.2} ms/frame ({:.0} fps)",
            secs * 1000.0 / n as f64,
            n as f64 / secs
        );
    }

    #[test]
    fn nv12_scaled_matches_reference_downscale() {
        // 随机画面：新实现（一步缩放+转色）和旧实现（先全尺寸转 BGRA 再盒式缩放）结果应接近
        let (sw, sh, dw, dh) = (96usize, 64usize, 24usize, 16usize);
        let mut nv12 = vec![0u8; sw * sh + sw * (sh / 2)];
        for (i, b) in nv12.iter_mut().enumerate() {
            // 避开高光饱和区（>235 时先转色后平均与先平均后转色会因 clamp 略有差异）
            *b = 16 + ((i * 37 + 11) % 180) as u8;
        }
        for b in nv12[sw * sh..].iter_mut() {
            *b = 128; // 色度置中，只比较亮度路径
        }
        let mut fast = Vec::new();
        nv12_to_bgra_scaled(&nv12, sw, false, sw, sh, sh, dw as u32, dh as u32, &mut fast).unwrap();
        // 参考：全尺寸转 BGRA
        let mut full = vec![0u8; sw * sh * 4];
        for y in 0..sh {
            for x in 0..sw {
                let yv = nv12[y * sw + x] as i32;
                let c = (yv - 16).max(0);
                let v = ((298 * c + 128) >> 8).clamp(0, 255) as u8;
                let o = (y * sw + x) * 4;
                full[o] = v;
                full[o + 1] = v;
                full[o + 2] = v;
                full[o + 3] = 255;
            }
        }
        // 参考：盒式缩小
        for y in 0..dh {
            let y0 = y * sh / dh;
            let y1 = (((y + 1) * sh + dh - 1) / dh).min(sh).max(y0 + 1);
            for x in 0..dw {
                let x0 = x * sw / dw;
                let x1 = (((x + 1) * sw + dw - 1) / dw).min(sw).max(x0 + 1);
                let (mut sum, mut n) = (0u32, 0u32);
                for sy in y0..y1 {
                    for sx in x0..x1 {
                        sum += full[(sy * sw + sx) * 4] as u32;
                        n += 1;
                    }
                }
                let want = (sum / n) as i32;
                let got = fast[(y * dw + x) * 4] as i32;
                assert!((want - got).abs() <= 3, "pixel {x},{y}: want {want} got {got}");
            }
        }
    }
}
