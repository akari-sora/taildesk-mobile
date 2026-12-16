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
            if let Some(s) = nal_start {
                if s < i {
                    nalus.push(&data[s..i]);
                }
            }
            let step = if is_4 { 4 } else { 3 };
            nal_start = Some(i + step);
            i += step;
        } else {
            i += 1;
        }
    }
    if let Some(s) = nal_start {
        if s < len {
            nalus.push(&data[s..]);
        }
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
}
