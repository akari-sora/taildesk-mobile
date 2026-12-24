#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum VideoCodecKind {
    H264,
    Hevc,
}

/// 切分 Annex-B 位元流，回傳不含起始碼 (00 00 01 / 00 00 00 01) 的純 NALU body slices
pub fn split_annexb_bodies(data: &[u8]) -> Vec<&[u8]> {
    let mut nalus = Vec::new();
    let len = data.len();
    let mut nal_start: Option<usize> = None;
    let mut i = 0;

    while i + 3 <= len {
        let is_4 = i + 4 <= len && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1;
        let is_3 = !is_4 && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1;

        if is_4 || is_3 {
            if let Some(s) = nal_start
                && s < i
            {
                nalus.push(&data[s..i]);
            }
            let step = if is_4 { 4 } else { 3 };
            nal_start = Some(i + step);
            i += step;
        } else {
            i += 1;
        }
    }
    if let Some(s) = nal_start
        && s < len
    {
        nalus.push(&data[s..]);
    }
    nalus
}

#[derive(Debug, Clone)]
pub struct ParsedAccessUnit<'a> {
    pub codec: VideoCodecKind,
    pub is_keyframe: bool,
    pub vps: Option<&'a [u8]>, // 純 NALU body（已去起始碼）
    pub sps: Option<&'a [u8]>, // 純 NALU body（已去起始碼）
    pub pps: Option<&'a [u8]>, // 純 NALU body（已去起始碼）
    pub payload_nalus: Vec<&'a [u8]>,
}

impl<'a> ParsedAccessUnit<'a> {
    pub fn parse(annexb: &'a [u8], codec: VideoCodecKind) -> Self {
        let bodies = split_annexb_bodies(annexb);
        let mut vps = None;
        let mut sps = None;
        let mut pps = None;
        let mut is_keyframe = false;
        let mut payload_nalus = Vec::with_capacity(bodies.len());

        for nalu in bodies {
            if nalu.is_empty() {
                continue;
            }
            match codec {
                VideoCodecKind::Hevc => {
                    let nal_type = (nalu[0] >> 1) & 0x3F;
                    match nal_type {
                        32 => vps = Some(nalu),
                        33 => sps = Some(nalu),
                        34 => pps = Some(nalu),
                        35 => {} // AUD 略過
                        16..=21 => {
                            // BLA / IDR / CRA 皆屬隨機存取關鍵幀
                            is_keyframe = true;
                            payload_nalus.push(nalu);
                        }
                        _ => payload_nalus.push(nalu),
                    }
                }
                VideoCodecKind::H264 => {
                    let nal_type = nalu[0] & 0x1F;
                    match nal_type {
                        7 => sps = Some(nalu),
                        8 => pps = Some(nalu),
                        9 => {} // AUD 略過
                        5 => {
                            is_keyframe = true;
                            payload_nalus.push(nalu);
                        }
                        _ => payload_nalus.push(nalu),
                    }
                }
            }
        }

        Self {
            codec,
            is_keyframe,
            vps,
            sps,
            pps,
            payload_nalus,
        }
    }

    pub fn has_complete_param_sets(&self) -> bool {
        match self.codec {
            VideoCodecKind::Hevc => self.vps.is_some() && self.sps.is_some() && self.pps.is_some(),
            VideoCodecKind::H264 => self.sps.is_some() && self.pps.is_some(),
        }
    }

    /// 這個存取單元帶的 SPS 寫的畫面寬高（已扣掉裁切）。沒帶 SPS 或 SPS 讀不懂就是 `None`
    pub fn dimensions(&self) -> Option<(u32, u32)> {
        let sps = self.sps?;
        match self.codec {
            VideoCodecKind::H264 => h264_sps_dimensions(sps),
            VideoCodecKind::Hevc => hevc_sps_dimensions(sps),
        }
    }

    /// Android AMediaFormat 專用：
    /// - HEVC 必須將 (00 00 00 01 + VPS + 00 00 00 01 + SPS + 00 00 00 01 + PPS) 合併放入單一 csd-0，無 csd-1/2！
    /// - H.264 則將 SPS 放 csd-0、PPS 放 csd-1。
    pub fn build_android_csd(&self) -> Option<(Vec<u8>, Option<Vec<u8>>)> {
        const START_CODE: [u8; 4] = [0, 0, 0, 1];
        match self.codec {
            VideoCodecKind::Hevc => {
                let (vps, sps, pps) = (self.vps?, self.sps?, self.pps?);
                let mut csd0 = Vec::with_capacity(12 + vps.len() + sps.len() + pps.len());
                csd0.extend_from_slice(&START_CODE);
                csd0.extend_from_slice(vps);
                csd0.extend_from_slice(&START_CODE);
                csd0.extend_from_slice(sps);
                csd0.extend_from_slice(&START_CODE);
                csd0.extend_from_slice(pps);
                Some((csd0, None))
            }
            VideoCodecKind::H264 => {
                let (sps, pps) = (self.sps?, self.pps?);
                let mut csd0 = Vec::with_capacity(4 + sps.len());
                csd0.extend_from_slice(&START_CODE);
                csd0.extend_from_slice(sps);
                let mut csd1 = Vec::with_capacity(4 + pps.len());
                csd1.extend_from_slice(&START_CODE);
                csd1.extend_from_slice(pps);
                Some((csd0, Some(csd1)))
            }
        }
    }

    /// iOS VideoToolbox 步驟 2 專用：將非參數集 NALU 轉為 4-byte Big-Endian 長度前綴 (HVCC / AVCC)
    /// (步驟 1 建 FormatDescription 直接讀 self.vps / self.sps / self.pps 純 NALU body)
    pub fn to_length_prefixed_hvcc_avcc(&self) -> Vec<u8> {
        let total_len: usize = self.payload_nalus.iter().map(|n| 4 + n.len()).sum();
        let mut out = Vec::with_capacity(total_len);
        for nalu in &self.payload_nalus {
            let len_be = (nalu.len() as u32).to_be_bytes();
            out.extend_from_slice(&len_be);
            out.extend_from_slice(nalu);
        }
        out
    }
}

/// SPS 超過這個長度就不讀。正常的 SPS 只有幾十個位元組，這是擋惡意輸入用的上限
const MAX_SPS_BYTES: usize = 4096;
/// 寬或高超過這個值就當成讀錯（跟 offer 的 maxWidth／maxHeight 上限同值）
const MAX_VIDEO_DIMENSION: u32 = 16384;

/// 拿掉防競爭位元組：00 00 03 變回 00 00
fn strip_emulation_prevention(data: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(data.len());
    let mut zeros = 0usize;
    for &b in data {
        if zeros >= 2 && b == 3 {
            zeros = 0;
            continue;
        }
        zeros = if b == 0 { zeros + 1 } else { 0 };
        out.push(b);
    }
    out
}

/// 由高位元往低位元讀。讀超過結尾一律回 `None`，不會 panic
struct BitReader<'a> {
    data: &'a [u8],
    pos: usize,
}

impl<'a> BitReader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self { data, pos: 0 }
    }

    fn bit(&mut self) -> Option<u32> {
        let byte = *self.data.get(self.pos / 8)?;
        let bit = (byte >> (7 - (self.pos % 8))) & 1;
        self.pos += 1;
        Some(u32::from(bit))
    }

    fn bits(&mut self, n: u32) -> Option<u32> {
        if n > 32 {
            return None;
        }
        let mut v = 0u64;
        for _ in 0..n {
            v = (v << 1) | u64::from(self.bit()?);
        }
        Some(v as u32)
    }

    fn skip(&mut self, n: usize) -> Option<()> {
        let end = self.pos.checked_add(n)?;
        if end > self.data.len().checked_mul(8)? {
            return None;
        }
        self.pos = end;
        Some(())
    }

    /// 無號 Exp-Golomb。前導 0 超過 31 個（值放不進 u32）就回 `None`
    fn ue(&mut self) -> Option<u32> {
        let mut zeros = 0u32;
        while self.bit()? == 0 {
            zeros += 1;
            if zeros > 31 {
                return None;
            }
        }
        let rest = self.bits(zeros)?;
        Some(((1u64 << zeros) - 1 + u64::from(rest)) as u32)
    }

    /// 有號 Exp-Golomb
    fn se(&mut self) -> Option<i32> {
        let k = i64::from(self.ue()?);
        let v = if k % 2 == 1 { (k + 1) / 2 } else { -(k / 2) };
        i32::try_from(v).ok()
    }
}

fn checked_dimensions(width: u32, height: u32) -> Option<(u32, u32)> {
    let ok = |v: u32| v > 0 && v <= MAX_VIDEO_DIMENSION;
    (ok(width) && ok(height)).then_some((width, height))
}

/// 全尺寸扣掉裁切量；裁切量比畫面還大就是讀錯
fn cropped(full: u32, crop_a: u32, crop_b: u32, unit: u32) -> Option<u32> {
    let crop = crop_a.checked_add(crop_b)?.checked_mul(unit)?;
    full.checked_sub(crop)
}

/// H.264 的 scaling_list()：只是要跳過它
fn skip_h264_scaling_list(r: &mut BitReader<'_>, size: usize) -> Option<()> {
    let mut last_scale = 8i32;
    let mut next_scale = 8i32;
    for _ in 0..size {
        if next_scale != 0 {
            let delta = r.se()?;
            next_scale = (last_scale.checked_add(delta)?.checked_add(256)?).rem_euclid(256);
        }
        if next_scale != 0 {
            last_scale = next_scale;
        }
    }
    Some(())
}

/// 從 H.264 SPS（純 NALU body，含 1 位元組標頭）讀出顯示寬高。
/// 讀不懂、被截斷或數值不合理一律回 `None`。
pub fn h264_sps_dimensions(sps_nalu: &[u8]) -> Option<(u32, u32)> {
    if sps_nalu.len() < 4 || sps_nalu.len() > MAX_SPS_BYTES || (sps_nalu[0] & 0x1F) != 7 {
        return None;
    }
    let rbsp = strip_emulation_prevention(&sps_nalu[1..]);
    let mut r = BitReader::new(&rbsp);

    let profile_idc = r.bits(8)?;
    r.skip(16)?; // constraint flags + level_idc
    r.ue()?; // seq_parameter_set_id

    let mut chroma_format_idc = 1u32;
    let mut separate_colour_plane = false;
    if matches!(profile_idc, 100 | 110 | 122 | 244 | 44 | 83 | 86 | 118 | 128 | 138 | 139 | 134 | 135) {
        chroma_format_idc = r.ue()?;
        if chroma_format_idc > 3 {
            return None;
        }
        if chroma_format_idc == 3 {
            separate_colour_plane = r.bit()? == 1;
        }
        r.ue()?; // bit_depth_luma_minus8
        r.ue()?; // bit_depth_chroma_minus8
        r.skip(1)?; // qpprime_y_zero_transform_bypass_flag
        if r.bit()? == 1 {
            let lists = if chroma_format_idc != 3 { 8 } else { 12 };
            for i in 0..lists {
                if r.bit()? == 1 {
                    skip_h264_scaling_list(&mut r, if i < 6 { 16 } else { 64 })?;
                }
            }
        }
    }

    r.ue()?; // log2_max_frame_num_minus4
    match r.ue()? {
        0 => {
            r.ue()?; // log2_max_pic_order_cnt_lsb_minus4
        }
        1 => {
            r.skip(1)?; // delta_pic_order_always_zero_flag
            r.se()?; // offset_for_non_ref_pic
            r.se()?; // offset_for_top_to_bottom_field
            let cycle = r.ue()?;
            if cycle > 255 {
                return None;
            }
            for _ in 0..cycle {
                r.se()?;
            }
        }
        2 => {}
        _ => return None,
    }
    r.ue()?; // max_num_ref_frames
    r.skip(1)?; // gaps_in_frame_num_value_allowed_flag

    let width_mbs = r.ue()?.checked_add(1)?;
    let height_map_units = r.ue()?.checked_add(1)?;
    let frame_mbs_only = r.bit()?;
    if frame_mbs_only == 0 {
        r.skip(1)?; // mb_adaptive_frame_field_flag
    }
    r.skip(1)?; // direct_8x8_inference_flag
    let (crop_l, crop_r, crop_t, crop_b) = if r.bit()? == 1 {
        (r.ue()?, r.ue()?, r.ue()?, r.ue()?)
    } else {
        (0, 0, 0, 0)
    };

    let chroma_array_type = if separate_colour_plane { 0 } else { chroma_format_idc };
    let (sub_w, sub_h) = match chroma_array_type {
        1 => (2, 2),
        2 => (2, 1),
        _ => (1, 1),
    };
    let field_factor = 2 - frame_mbs_only;
    let full_w = width_mbs.checked_mul(16)?;
    let full_h = height_map_units.checked_mul(16)?.checked_mul(field_factor)?;
    let width = cropped(full_w, crop_l, crop_r, sub_w)?;
    let height = cropped(full_h, crop_t, crop_b, sub_h * field_factor)?;
    checked_dimensions(width, height)
}

/// 從 HEVC SPS（純 NALU body，含 2 位元組標頭）讀出顯示寬高（已扣掉 conformance window）。
/// 讀不懂、被截斷或數值不合理一律回 `None`。
pub fn hevc_sps_dimensions(sps_nalu: &[u8]) -> Option<(u32, u32)> {
    if sps_nalu.len() < 4 || sps_nalu.len() > MAX_SPS_BYTES || ((sps_nalu[0] >> 1) & 0x3F) != 33 {
        return None;
    }
    let rbsp = strip_emulation_prevention(&sps_nalu[2..]);
    let mut r = BitReader::new(&rbsp);

    r.skip(4)?; // sps_video_parameter_set_id
    let max_sub_layers_minus1 = r.bits(3)? as usize;
    r.skip(1)?; // sps_temporal_id_nesting_flag

    // profile_tier_level()：general 的 profile 佔 88 位元，level 佔 8 位元
    r.skip(88 + 8)?;
    let mut sub_layer_present = [(false, false); 8];
    for slot in sub_layer_present.iter_mut().take(max_sub_layers_minus1) {
        *slot = (r.bit()? == 1, r.bit()? == 1);
    }
    if max_sub_layers_minus1 > 0 {
        r.skip(2 * (8 - max_sub_layers_minus1))?; // reserved_zero_2bits
    }
    for &(profile_present, level_present) in sub_layer_present.iter().take(max_sub_layers_minus1) {
        if profile_present {
            r.skip(88)?;
        }
        if level_present {
            r.skip(8)?;
        }
    }

    r.ue()?; // sps_seq_parameter_set_id
    let chroma_format_idc = r.ue()?;
    if chroma_format_idc > 3 {
        return None;
    }
    if chroma_format_idc == 3 {
        r.skip(1)?; // separate_colour_plane_flag
    }
    let full_w = r.ue()?;
    let full_h = r.ue()?;
    let (crop_l, crop_r, crop_t, crop_b) = if r.bit()? == 1 {
        (r.ue()?, r.ue()?, r.ue()?, r.ue()?)
    } else {
        (0, 0, 0, 0)
    };
    let (sub_w, sub_h) = match chroma_format_idc {
        1 => (2, 2),
        2 => (2, 1),
        _ => (1, 1),
    };
    let width = cropped(full_w, crop_l, crop_r, sub_w)?;
    let height = cropped(full_h, crop_t, crop_b, sub_h)?;
    checked_dimensions(width, height)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_hevc_csd0_concat_and_hvcc_conversion() {
        let sample_annexb = [
            0, 0, 0, 1, 0x40, 0x01, 0xAA, // VPS (type 32: 0x40 >> 1 = 32)
            0, 0, 0, 1, 0x42, 0x01, 0xBB, // SPS (type 33: 0x42 >> 1 = 33)
            0, 0, 1, 0x44, 0x01, 0xCC,    // PPS (type 34: 0x44 >> 1 = 34)
            0, 0, 0, 1, 0x26, 0x01, 0xDE, 0xAD, // IDR_W_RADL (type 19: 0x26 >> 1 = 19)
        ];
        let au = ParsedAccessUnit::parse(&sample_annexb, VideoCodecKind::Hevc);
        assert!(au.is_keyframe);
        assert!(au.has_complete_param_sets());
        assert_eq!(au.vps.unwrap(), &[0x40, 0x01, 0xAA]);

        let (csd0, csd1) = au.build_android_csd().unwrap();
        assert!(csd1.is_none());
        assert_eq!(
            csd0,
            vec![
                0, 0, 0, 1, 0x40, 0x01, 0xAA,
                0, 0, 0, 1, 0x42, 0x01, 0xBB,
                0, 0, 0, 1, 0x44, 0x01, 0xCC,
            ]
        );

        let hvcc = au.to_length_prefixed_hvcc_avcc();
        assert_eq!(hvcc, vec![0, 0, 0, 4, 0x26, 0x01, 0xDE, 0xAD]);
    }

    // ── SPS 寬高 ──
    // 下面的 SPS 位元組都是測試裡用位元寫入器自己拼出來的合成資料，不是從任何主機擷取的。

    struct BitWriter {
        bytes: Vec<u8>,
        bit_len: usize,
    }

    impl BitWriter {
        fn new() -> Self {
            Self { bytes: Vec::new(), bit_len: 0 }
        }

        fn bit(&mut self, b: u32) {
            if self.bit_len.is_multiple_of(8) {
                self.bytes.push(0);
            }
            if b != 0 {
                *self.bytes.last_mut().unwrap() |= 1 << (7 - (self.bit_len % 8));
            }
            self.bit_len += 1;
        }

        fn bits(&mut self, value: u64, n: u32) {
            for i in (0..n).rev() {
                self.bit(((value >> i) & 1) as u32);
            }
        }

        fn ue(&mut self, value: u32) {
            let code = u64::from(value) + 1;
            let len = 64 - code.leading_zeros();
            self.bits(0, len - 1);
            self.bits(code, len);
        }

        fn se(&mut self, value: i32) {
            let v = i64::from(value);
            let code = if v > 0 { 2 * v - 1 } else { -2 * v };
            self.ue(code as u32);
        }

        /// rbsp_trailing_bits：一個 1 再補 0 到整位元組
        fn finish(mut self) -> Vec<u8> {
            self.bit(1);
            while !self.bit_len.is_multiple_of(8) {
                self.bit(0);
            }
            self.bytes
        }
    }

    /// 標頭加上補了防競爭位元組的 RBSP
    fn nalu(header: &[u8], rbsp: &[u8]) -> Vec<u8> {
        let mut out = header.to_vec();
        let mut zeros = 0;
        for &b in rbsp {
            if zeros >= 2 && b <= 3 {
                out.push(3);
                zeros = 0;
            }
            zeros = if b == 0 { zeros + 1 } else { 0 };
            out.push(b);
        }
        out
    }

    struct H264Sps {
        profile_idc: u32,
        chroma_format_idc: u32,
        scaling_matrix: bool,
        poc_type: u32,
        width_mbs: u32,
        height_map_units: u32,
        frame_mbs_only: bool,
        crop: Option<(u32, u32, u32, u32)>,
    }

    impl H264Sps {
        fn baseline(width_mbs: u32, height_map_units: u32) -> Self {
            Self {
                profile_idc: 66,
                chroma_format_idc: 1,
                scaling_matrix: false,
                poc_type: 0,
                width_mbs,
                height_map_units,
                frame_mbs_only: true,
                crop: None,
            }
        }

        fn build(&self) -> Vec<u8> {
            let mut w = BitWriter::new();
            w.bits(u64::from(self.profile_idc), 8);
            w.bits(0, 8); // constraint flags
            w.bits(31, 8); // level_idc
            w.ue(0); // sps id
            if self.profile_idc == 100 {
                w.ue(self.chroma_format_idc);
                if self.chroma_format_idc == 3 {
                    w.bit(0);
                }
                w.ue(0);
                w.ue(0);
                w.bit(0);
                w.bit(u32::from(self.scaling_matrix));
                if self.scaling_matrix {
                    // 第一張表給 16 個 delta，其餘 7 張不給
                    w.bit(1);
                    for _ in 0..16 {
                        w.se(1);
                    }
                    for _ in 0..7 {
                        w.bit(0);
                    }
                }
            }
            w.ue(0); // log2_max_frame_num_minus4
            w.ue(self.poc_type);
            match self.poc_type {
                0 => w.ue(2),
                1 => {
                    w.bit(0);
                    w.se(-3);
                    w.se(5);
                    w.ue(2);
                    w.se(1);
                    w.se(-1);
                }
                _ => {}
            }
            w.ue(1); // max_num_ref_frames
            w.bit(0);
            w.ue(self.width_mbs - 1);
            w.ue(self.height_map_units - 1);
            w.bit(u32::from(self.frame_mbs_only));
            if !self.frame_mbs_only {
                w.bit(0);
            }
            w.bit(1); // direct_8x8_inference_flag
            match self.crop {
                Some((l, r, t, b)) => {
                    w.bit(1);
                    w.ue(l);
                    w.ue(r);
                    w.ue(t);
                    w.ue(b);
                }
                None => w.bit(0),
            }
            w.bit(0); // vui_parameters_present_flag
            nalu(&[0x67], &w.finish())
        }
    }

    #[test]
    fn h264_sps_1080p_uses_the_bottom_crop() {
        let mut sps = H264Sps::baseline(120, 68);
        sps.crop = Some((0, 0, 0, 4)); // 1088 - 4*2 = 1080
        assert_eq!(h264_sps_dimensions(&sps.build()), Some((1920, 1080)));
    }

    #[test]
    fn h264_sps_without_cropping() {
        assert_eq!(h264_sps_dimensions(&H264Sps::baseline(80, 45).build()), Some((1280, 720)));
    }

    #[test]
    fn h264_high_profile_with_scaling_lists_and_poc_type_1() {
        let mut sps = H264Sps::baseline(160, 90);
        sps.profile_idc = 100;
        sps.scaling_matrix = true;
        sps.poc_type = 1;
        assert_eq!(h264_sps_dimensions(&sps.build()), Some((2560, 1440)));
    }

    #[test]
    fn h264_crop_units_follow_chroma_format_and_field_coding() {
        // 4:4:4：裁切單位是 1 像素
        let mut sps = H264Sps::baseline(10, 10);
        sps.profile_idc = 100;
        sps.chroma_format_idc = 3;
        sps.crop = Some((1, 2, 3, 4));
        assert_eq!(h264_sps_dimensions(&sps.build()), Some((157, 153)));

        // 場編碼：高度乘 2，垂直裁切單位也乘 2
        let mut sps = H264Sps::baseline(120, 34);
        sps.frame_mbs_only = false;
        sps.crop = Some((0, 0, 0, 2)); // 34*16*2 = 1088，再扣 2*2*2 = 8
        assert_eq!(h264_sps_dimensions(&sps.build()), Some((1920, 1080)));
    }

    #[test]
    fn h264_crop_larger_than_the_picture_is_rejected() {
        let mut sps = H264Sps::baseline(2, 2);
        sps.crop = Some((16, 16, 0, 0));
        assert_eq!(h264_sps_dimensions(&sps.build()), None);
    }

    fn hevc_sps(
        max_sub_layers_minus1: u32,
        chroma_format_idc: u32,
        width: u32,
        height: u32,
        window: Option<(u32, u32, u32, u32)>,
    ) -> Vec<u8> {
        let mut w = BitWriter::new();
        w.bits(0, 4); // vps id
        w.bits(u64::from(max_sub_layers_minus1), 3);
        w.bit(1);
        // general profile_tier_level：profile_space 0、tier 0、profile_idc 1，
        // 相容旗標 32 位元，接著 48 位元的限制旗標全 0（一定會產生防競爭位元組）
        w.bits(1, 8);
        w.bits(0x6000_0000, 32);
        w.bits(0, 48);
        w.bits(153, 8); // general_level_idc
        for i in 0..max_sub_layers_minus1 {
            w.bit(u32::from(i == 0)); // 第一個子層帶 profile
            w.bit(1); // 每個子層都帶 level
        }
        if max_sub_layers_minus1 > 0 {
            for _ in max_sub_layers_minus1..8 {
                w.bits(0, 2);
            }
        }
        for i in 0..max_sub_layers_minus1 {
            if i == 0 {
                w.bits(1, 8);
                w.bits(0x6000_0000, 32);
                w.bits(0, 48);
            }
            w.bits(120, 8);
        }
        w.ue(0); // sps id
        w.ue(chroma_format_idc);
        if chroma_format_idc == 3 {
            w.bit(0);
        }
        w.ue(width);
        w.ue(height);
        match window {
            Some((l, r, t, b)) => {
                w.bit(1);
                w.ue(l);
                w.ue(r);
                w.ue(t);
                w.ue(b);
            }
            None => w.bit(0),
        }
        w.ue(0); // bit_depth_luma_minus8，後面的欄位解析器不讀
        nalu(&[0x42, 0x01], &w.finish())
    }

    #[test]
    fn hevc_sps_1080p_uses_the_conformance_window() {
        let sps = hevc_sps(0, 1, 1920, 1088, Some((0, 0, 0, 4)));
        // 確認這組資料真的含防競爭位元組，才算測到那條路
        assert!(sps.windows(3).any(|w| w == [0, 0, 3]));
        assert_eq!(hevc_sps_dimensions(&sps), Some((1920, 1080)));
    }

    #[test]
    fn hevc_sps_with_sub_layers_and_no_window() {
        assert_eq!(hevc_sps_dimensions(&hevc_sps(2, 1, 3840, 2160, None)), Some((3840, 2160)));
        assert_eq!(hevc_sps_dimensions(&hevc_sps(6, 1, 2560, 1440, None)), Some((2560, 1440)));
    }

    #[test]
    fn hevc_window_units_follow_chroma_format() {
        // 4:2:2：水平單位 2、垂直單位 1
        assert_eq!(hevc_sps_dimensions(&hevc_sps(0, 2, 1280, 720, Some((1, 1, 2, 2)))), Some((1276, 716)));
        // 4:4:4：兩個方向都是 1
        assert_eq!(hevc_sps_dimensions(&hevc_sps(0, 3, 1280, 720, Some((1, 1, 2, 2)))), Some((1278, 716)));
    }

    #[test]
    fn access_unit_reports_the_sps_dimensions() {
        let mut annexb = Vec::new();
        let mut crop = H264Sps::baseline(120, 68);
        crop.crop = Some((0, 0, 0, 4));
        for body in [crop.build(), vec![0x68, 0xCE, 0x38, 0x80], vec![0x65, 0x88, 0x84]] {
            annexb.extend_from_slice(&[0, 0, 0, 1]);
            annexb.extend_from_slice(&body);
        }
        let au = ParsedAccessUnit::parse(&annexb, VideoCodecKind::H264);
        assert!(au.is_keyframe && au.has_complete_param_sets());
        assert_eq!(au.dimensions(), Some((1920, 1080)));

        let delta = ParsedAccessUnit::parse(&[0, 0, 0, 1, 0x41, 0x9A], VideoCodecKind::H264);
        assert_eq!(delta.dimensions(), None);
    }

    #[test]
    fn wrong_nal_type_or_oversized_sps_is_rejected() {
        let h264 = H264Sps::baseline(80, 45).build();
        let hevc = hevc_sps(0, 1, 1280, 720, None);
        assert_eq!(hevc_sps_dimensions(&h264), None);
        assert_eq!(h264_sps_dimensions(&hevc), None);

        let mut huge = h264.clone();
        huge.resize(MAX_SPS_BYTES + 1, 0xFF);
        assert_eq!(h264_sps_dimensions(&huge), None);

        // 寬度超過上限
        assert_eq!(h264_sps_dimensions(&H264Sps::baseline(2000, 45).build()), None);
        assert_eq!(hevc_sps_dimensions(&hevc_sps(0, 1, 70000, 720, None)), None);
        assert_eq!(hevc_sps_dimensions(&hevc_sps(0, 1, 0, 720, None)), None);
    }

    #[test]
    fn truncated_and_garbage_sps_never_panics() {
        let in_range = |d: Option<(u32, u32)>| {
            d.is_none_or(|(w, h)| (1..=MAX_VIDEO_DIMENSION).contains(&w) && (1..=MAX_VIDEO_DIMENSION).contains(&h))
        };

        // 每一種截斷長度
        let mut crop = H264Sps::baseline(120, 68);
        crop.profile_idc = 100;
        crop.scaling_matrix = true;
        crop.poc_type = 1;
        crop.crop = Some((0, 0, 0, 4));
        let h264 = crop.build();
        let hevc = hevc_sps(6, 1, 1920, 1088, Some((0, 0, 0, 4)));
        for len in 0..h264.len() {
            assert!(in_range(h264_sps_dimensions(&h264[..len])));
        }
        for len in 0..hevc.len() {
            assert!(in_range(hevc_sps_dimensions(&hevc[..len])));
        }
        assert_eq!(h264_sps_dimensions(&h264[..6]), None);
        assert_eq!(hevc_sps_dimensions(&hevc[..10]), None);
        assert_eq!(h264_sps_dimensions(&[]), None);
        assert_eq!(hevc_sps_dimensions(&[]), None);

        // 全 0（Exp-Golomb 的前導 0 沒有盡頭）、全 1、全是防競爭樣式
        for fill in [0x00u8, 0xFF, 0x03] {
            for len in [4usize, 16, 64, 1024, MAX_SPS_BYTES] {
                let mut a = vec![fill; len];
                a[0] = 0x67;
                assert!(in_range(h264_sps_dimensions(&a)));
                a[0] = 0x64 | 0x03; // 仍是 type 7
                a[1] = 100; // 走 high profile 那條路
                assert!(in_range(h264_sps_dimensions(&a)));
                let mut b = vec![fill; len];
                b[0] = 0x42;
                b[1] = 0x01;
                assert!(in_range(hevc_sps_dimensions(&b)));
            }
        }

        // 固定種子的偽隨機位元組，以及把合法 SPS 的每個位元組逐一改壞
        let mut state = 0x2545_F491_4F6C_DD1Du64;
        let mut next = move || {
            state ^= state << 13;
            state ^= state >> 7;
            state ^= state << 17;
            (state >> 24) as u8
        };
        for round in 0..4000 {
            let len = 4 + (round % 96);
            let mut a: Vec<u8> = (0..len).map(|_| next()).collect();
            a[0] = 0x67;
            if round % 2 == 0 {
                a[1] = 100;
            }
            assert!(in_range(h264_sps_dimensions(&a)));
            a[0] = 0x42;
            a[1] = 0x01;
            assert!(in_range(hevc_sps_dimensions(&a)));
        }
        for i in 1..h264.len() {
            for flip in [0x01u8, 0x80, 0xFF] {
                let mut a = h264.clone();
                a[i] ^= flip;
                assert!(in_range(h264_sps_dimensions(&a)));
            }
        }
        for i in 2..hevc.len() {
            for flip in [0x01u8, 0x80, 0xFF] {
                let mut a = hevc.clone();
                a[i] ^= flip;
                assert!(in_range(hevc_sps_dimensions(&a)));
            }
        }
    }
}
