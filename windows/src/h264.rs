//! Windows Media Foundation H.264 解码（系统自带 CMSH264DecoderMFT，可走 GPU 解码）。
//!
//! 输入：Android MediaCodec 硬件编码器输出的 Annex-B 码流（首帧带 SPS/PPS）。
//! 输出：BGRA/RGBA 帧（由 MF 的 NV12 输出做一次 CPU 颜色转换得到）。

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
#[allow(dead_code)]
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

    /// 喂入一帧 Annex-B H.264 数据，返回解出的 RGBA 帧（一般 0 或 1 帧）。
    pub fn decode(&mut self, data: &[u8]) -> Vec<(u32, u32, Vec<u8>)> {
        let mut frames = Vec::new();
        if data.is_empty() {
            return frames;
        }
        if !self.configured {
            let seq = extract_sequence_header(data);
            if let Err(e) = self.configure(seq.as_deref()) {
                eprintln!("[mirror] h264 configure failed: {e:#}");
                return frames;
            }
        }
        unsafe {
            let sample = match MFCreateSample() {
                Ok(s) => s,
                Err(_) => return frames,
            };
            let buf = match MFCreateMemoryBuffer(data.len() as u32) {
                Ok(b) => b,
                Err(_) => return frames,
            };
            let mut ptr: *mut u8 = std::ptr::null_mut();
            if buf.Lock(&mut ptr, None, None).is_err() {
                return frames;
            }
            std::ptr::copy_nonoverlapping(data.as_ptr(), ptr, data.len());
            let _ = buf.Unlock();
            let _ = buf.SetCurrentLength(data.len() as u32);
            let _ = sample.AddBuffer(&buf);
            self.ts += 166_666; // ~60fps ticks，解码器只要求单调递增
            let _ = sample.SetSampleTime(self.ts);
            let _ = sample.SetSampleDuration(166_666);
            if let Err(e) = self.transform.ProcessInput(0, &sample, 0) {
                // 输入被拒收（例如缺 SPS/PPS）：等下一个关键帧
                let _ = e;
                return frames;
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
                    if let Some(rgba) = self.sample_to_rgba(&s) {
                        frames.push(rgba);
                    }
                } else {
                    break;
                }
            }
        }
        frames
    }

    unsafe fn sample_to_rgba(&self, sample: &windows::Win32::Media::MediaFoundation::IMFSample) -> Option<(u32, u32, Vec<u8>)> {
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
        let w = out_w;
        let h = out_h;
        let data = std::slice::from_raw_parts(ptr, len as usize);
        let stride = if self.stride > 0 {
            self.stride as usize
        } else {
            (-self.stride) as usize
        }
        .max(w);
        let full_h = self.height as usize;
        let y_size = stride.checked_mul(full_h)?;
        if data.len() < y_size + stride * (full_h / 2).max(1) {
            let _ = buf.Unlock();
            return None;
        }
        let uv_base = y_size;
        let mut rgba = vec![0u8; w * h * 4];
        for y in 0..h {
            let sy = if self.stride > 0 { y } else { h - 1 - y };
            let yp = data.as_ptr().add(sy * stride);
            let uvp = data.as_ptr().add(uv_base + (sy / 2) * stride);
            let out_row = rgba.as_mut_ptr().add(y * w * 4);
            for x in 0..w {
                let yv = *yp.add(x) as i32;
                let u = *uvp.add((x / 2) * 2) as i32 - 128;
                let v = *uvp.add((x / 2) * 2 + 1) as i32 - 128;
                let c = (yv - 16).max(0);
                let r = ((298 * c + 409 * v + 128) >> 8).clamp(0, 255);
                let g = ((298 * c - 100 * u - 208 * v + 128) >> 8).clamp(0, 255);
                let b = ((298 * c + 516 * u + 128) >> 8).clamp(0, 255);
                // 直接写 BGRA（DIB 原生字节序），UI 线程可整块 memcpy 更新 DIB
                *out_row.add(x * 4) = b as u8;
                *out_row.add(x * 4 + 1) = g as u8;
                *out_row.add(x * 4 + 2) = r as u8;
                *out_row.add(x * 4 + 3) = 255;
            }
        }
        let _ = buf.Unlock();
        Some((out_w as u32, out_h as u32, rgba))
    }
}

impl Drop for Decoder {
    fn drop(&mut self) {
        unsafe {
            let _ = MFShutdown();
        }
    }
}

