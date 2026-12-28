//! Windows Media Foundation H.264 解码（系统自带 CMSH264DecoderMFT，可走 GPU 解码）。
//!
//! 输入：Android MediaCodec 硬件编码器输出的 Annex-B 码流（首帧带 SPS/PPS）。
//! 输出：NV12 帧在解码线程里**一步**完成「按 UI 显示尺寸缩放 + YUV→BGRA」写入复用缓冲，
//! 不再先转一整张全尺寸 RGBA 再在别处做一遍带除法的整数缩放（每帧省掉两次大分配和一次全图像素遍历）。
//! 底层是 CPU 颜色转换（CPU 20fps 720x1600 → 显示尺寸占用很小，瓶颈不在 MF 解码本身）。

use anyhow::{Context, Result};
use windows::Win32::Media::MediaFoundation::{
    CMSH264DecoderMFT, IMFMediaBuffer, IMFMediaType, IMFTransform, MFCreateMemoryBuffer,
    MFCreateMediaType, MFCreateSample, MFShutdown, MFStartup, MFSTARTUP_FULL,
    MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, MFT_MESSAGE_NOTIFY_START_OF_STREAM,
    MFT_OUTPUT_DATA_BUFFER, MFT_OUTPUT_STREAM_PROVIDES_SAMPLES, MFMediaType_Video,
    MFVideoFormat_H264, MFVideoFormat_NV12, MF_E_TRANSFORM_NEED_MORE_INPUT,
    MF_E_TRANSFORM_STREAM_CHANGE, MF_MT_DEFAULT_STRIDE, MF_MT_FRAME_SIZE, MF_MT_MAJOR_TYPE,
    MF_MT_MPEG_SEQUENCE_HEADER, MF_MT_SUBTYPE, MF_VERSION,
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

    /// 喂入一帧 Annex-B H.264 数据，解出的画面直接缩放到 `target_w × target_h` 并转成 BGRA，
    /// 通过回调交给上层（回调参数：源宽、源高、输出宽、输出高、BGRA 像素切片）。
    /// 返回解出的帧数（一般 0 或 1）。
    pub fn decode_scaled<F: FnMut(u32, u32, u32, u32, &[u8])>(
        &mut self,
        data: &[u8],
        target_w: u32,
        target_h: u32,
        mut on_frame: F,
    ) -> usize {
        let mut count = 0usize;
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
                let mut held: Option<windows::Win32::Media::MediaFoundation::IMFSample> = None;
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
                    out_buf.pSample = std::mem::ManuallyDrop::new(Some(os.clone()));
                    held = Some(os);
                }
                let mut status = 0u32;
                let mut arr = [out_buf];
                let res = self.transform.ProcessOutput(0, &mut arr, &mut status);
                let got = std::mem::ManuallyDrop::into_inner(std::ptr::read(&arr[0].pSample));
                if let Err(e) = res {
                    let code = e.code();
                    if code == MF_E_TRANSFORM_NEED_MORE_INPUT {
                        break;
                    }
                    if code == MF_E_TRANSFORM_STREAM_CHANGE {
                        if let Err(ce) = self.select_output_type() {
                            eprintln!("[mirror] h264 stream change failed: {ce:#}");
                            break;
                        }
                        continue;
                    }
                    eprintln!("[mirror] h264 decode error: {:#x}", code.0);
                    break;
                }
                let _ = held;
                if let Some(s) = got {
                    if let Some((sw, sh, dw, dh)) = self.sample_to_scaled(&s, target_w, target_h) {
                        on_frame(sw, sh, dw, dh, &self.scratch);
                        count += 1;
                    }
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
        sample: &windows::Win32::Media::MediaFoundation::IMFSample,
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

/// NV12 → 指定尺寸 BGRA（DIB 原生字节序，alpha=255）。
///
/// 缩放用区域平均（缩小）或最近邻（放大），并和 BT.601 limited-range YUV→RGB 合并在同一趟里：
/// 只遍历输出尺寸的像素，每个目标像素直接把源区域里的 Y 取平均，色度取源区域中心的一个采样。
/// 输出尺寸不大于源尺寸（PC 窗口里投屏区域通常比 720x1600 小）。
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
    if src_w == 0 || src_h == 0 || full_h == 0 {
        return None;
    }
    let uv_off = stride.checked_mul(full_h)?;
    let uv_h = (full_h / 2).max(1);
    if data.len() < uv_off + stride * uv_h {
        return None;
    }
    // 目标尺寸：UI 还没画过（0）或离谱值就按源尺寸 1:1；不放大超过源尺寸
    let (dw, dh) = if target_w >= 16 && target_h >= 16 && target_w <= 2048 && target_h <= 4096 {
        ((target_w as usize).min(src_w).max(1), (target_h as usize).min(src_h).max(1))
    } else {
        (src_w, src_h)
    };
    let n = dw * dh * 4;
    if out.len() != n {
        out.resize(n, 0);
    }

    // 每个输出列对应的源列区间 [x0, x1)
    let mut xs: Vec<(u32, u32)> = Vec::with_capacity(dw);
    for x in 0..dw {
        let x0 = x * src_w / dw;
        let mut x1 = ((x + 1) * src_w + dw - 1) / dw;
        if x1 <= x0 {
            x1 = x0 + 1;
        }
        xs.push((x0 as u32, x1.min(src_w) as u32));
    }

    let src_ptr = data.as_ptr();
    let out_ptr = out.as_mut_ptr();
    let src_w32 = src_w as u32;
    // 预先算好每个输出列覆盖的源列 span，内层循环不再做整数除法
    for y in 0..dh {
        let y0 = y * src_h / dh;
        let mut y1 = ((y + 1) * src_h + dh - 1) / dh;
        if y1 <= y0 {
            y1 = y0 + 1;
        }
        let y1 = y1.min(src_h);
        let row_count = (y1 - y0) as u32;
        let yc = ((y0 + y1) / 2).min(src_h - 1);
        let uv_row_idx = (yc / 2).min(uv_h - 1);
        let uv_row = if flipped { (uv_h - 1).saturating_sub(uv_row_idx) } else { uv_row_idx };
        let uv_ptr = unsafe { src_ptr.add(uv_off + uv_row * stride) };
        let dst_row = unsafe { out_ptr.add(y * dw * 4) };
        unsafe {
            for x in 0..dw {
                let (x0, x1) = *xs.get_unchecked(x);
                let mut sum = 0u32;
                if row_count == 1 {
                    let ry = if flipped { src_h - 1 - y0 } else { y0 };
                    let row_ptr = src_ptr.add(ry * stride);
                    for sx in x0..x1 {
                        sum += *row_ptr.add(sx as usize) as u32;
                    }
                } else {
                    for sy in y0..y1 {
                        let ry = if flipped { src_h - 1 - sy } else { sy };
                        let row_ptr = src_ptr.add(ry * stride);
                        for sx in x0..x1 {
                            sum += *row_ptr.add(sx as usize) as u32;
                        }
                    }
                }
                let cnt = row_count * (x1 - x0);
                let yv = if cnt == 1 {
                    sum as i32
                } else {
                    ((sum * inv_count(cnt) + 32768) >> 16) as i32
                };
                let cx = ((((x0 + x1) / 2).min(src_w32 - 1)) / 2) as usize * 2;
                write_bgra(dst_row, x, yv, uv_ptr, cx);
            }
        }
    }
    Some((src_w as u32, src_h as u32, dw as u32, dh as u32))
}

/// 1/cnt 的 16.16 定点倒数表（cnt 为单像素覆盖的源像素数，缩小倍数不大时 ≤ 256）。
/// 原来内层每个输出像素都做一次 `65536 / cnt` 整数除法（~20+ cycles），这是转色耗时的主要来源之一。
const fn make_recip() -> [u32; 257] {
    let mut t = [0u32; 257];
    let mut i = 1usize;
    while i <= 256 {
        t[i] = (65536u32 + (i as u32) / 2) / (i as u32);
        i += 1;
    }
    t
}
static RECIP: [u32; 257] = make_recip();

#[inline(always)]
fn inv_count(cnt: u32) -> u32 {
    if (cnt as usize) < RECIP.len() {
        RECIP[cnt as usize]
    } else {
        65536 / cnt
    }
}

#[inline(always)]
unsafe fn write_bgra(dst_row: *mut u8, x: usize, yv: i32, uv_ptr: *const u8, uv_x: usize) {
    let u = *uv_ptr.add(uv_x) as i32 - 128;
    let v = *uv_ptr.add(uv_x + 1) as i32 - 128;
    let c = (yv - 16).max(0);
    let y298 = 298 * c;
    let r = (y298 + 409 * v + 128) >> 8;
    let g = (y298 - 100 * u - 208 * v + 128) >> 8;
    let b = (y298 + 516 * u + 128) >> 8;
    let dp = dst_row.add(x * 4);
    *dp = b.clamp(0, 255) as u8;
    *dp.add(1) = g.clamp(0, 255) as u8;
    *dp.add(2) = r.clamp(0, 255) as u8;
    *dp.add(3) = 255;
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
