//! A second of sound for a client that asked for it: 440 Hz left, 660 Hz right, half a second on, half a second off.
//! The packets come from Apple's encoder, set up as in the Mac host, so nothing here has to encode.

use std::sync::Arc;

/// One after the other: two bytes of length, big endian, then the packet
const TONE: &[u8] = include_bytes!("tone.opus");

/// The 50 packets of 20 ms, to be sent round and round
pub fn packets() -> Vec<Arc<[u8]>> {
    let mut rest = TONE;
    let mut out = Vec::new();
    while let [high, low, tail @ ..] = rest {
        let (packet, after) = tail.split_at(usize::from(u16::from_be_bytes([*high, *low])));
        out.push(packet.into());
        rest = after;
    }
    out
}

#[cfg(test)]
mod tests {
    #[test]
    fn a_second_of_stereo_in_packets_of_20_ms() {
        let packets = super::packets();
        assert_eq!(packets.len(), 50);
        // 0xFC: full band, 20 ms, stereo, one frame
        assert!(packets.iter().all(|p| p[0] == 0xFC && p.len() < 1200));
    }
}
