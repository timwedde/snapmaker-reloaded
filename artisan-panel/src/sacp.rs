//! SACP v1 on the Artisan touchscreen UART. Only controller-to-screen frames
//! reach the worker. Subscription reports also carry the ACK attribute.
mod uart;

use std::{path::Path, time::Duration};

const MAX: usize = 1024;
const SCREEN: u8 = 2;
const CONTROLLER: u8 = 1;

#[derive(Debug)]
pub struct Frame {
    pub set: u8,
    pub id: u8,
    pub seq: u16,
    pub ack: bool,
    pub data: Vec<u8>,
}

pub struct Link {
    port: uart::Port,
    pending: Vec<u8>,
    sequence: u16,
}

impl Link {
    pub fn open(path: &Path) -> Result<Self, String> {
        Ok(Self {
            port: uart::Port::open(path).map_err(|e| format!("{}: {e}", path.display()))?,
            pending: Vec::with_capacity(MAX * 2),
            sequence: 0,
        })
    }

    /// Only on an exclusive update link. Discard buffered replies from earlier
    /// sessions and keep both this probe and the following START in uint8 range.
    pub(crate) fn probe_product(&mut self) -> Result<u16, String> {
        self.pending.clear();
        self.port.discard_input()?;
        self.sequence = 1 + self.sequence % 254;
        self.send(1, 0x21, &[])
    }

    pub fn send(&mut self, set: u8, id: u8, data: &[u8]) -> Result<u16, String> {
        let seq = self.sequence;
        self.port.write(&encode(set, id, seq, false, data)?)?;
        self.sequence = seq.wrapping_add(1);
        Ok(seq)
    }

    pub fn ack(&mut self, frame: &Frame, data: &[u8]) -> Result<(), String> {
        if frame.ack {
            return Err("Cannot acknowledge an ACK".into());
        }
        self.port
            .write(&encode(frame.set, frame.id, frame.seq, true, data)?)
    }

    pub fn recv(&mut self, timeout: Duration) -> Result<Option<Frame>, String> {
        let start = std::time::Instant::now();
        let mut buf = [0; MAX];
        loop {
            if let Some(frame) = decode(&mut self.pending) {
                return Ok(Some(frame));
            }
            let n = self.port.read(&mut buf, start, timeout)?;
            if n == 0 {
                return Ok(None);
            }
            self.pending.extend_from_slice(&buf[..n]);
            if start.elapsed() >= timeout {
                return Ok(decode(&mut self.pending));
            }
        }
    }
}

fn encode(set: u8, id: u8, seq: u16, ack: bool, data: &[u8]) -> Result<Vec<u8>, String> {
    // Only the bootloader's AD/02 ACK carries up to 2000 firmware bytes.
    let limit = if ack && (set, id) == (0xad, 2) {
        2048
    } else {
        MAX
    };
    if data.len() > limit - 15 {
        return Err("SACP frame exceeds UART limit".into());
    }
    let mut bytes = Vec::with_capacity(data.len() + 15);
    bytes.extend([0xaa, 0x55]);
    bytes.extend((data.len() as u16 + 8).to_le_bytes());
    bytes.extend([1, CONTROLLER]);
    bytes.extend([crc8(&bytes), SCREEN, ack as u8]);
    bytes.extend(seq.to_le_bytes());
    bytes.extend([set, id]);
    bytes.extend_from_slice(data);
    bytes.extend(checksum(&bytes[7..]).to_le_bytes());
    Ok(bytes)
}

fn crc8(bytes: &[u8]) -> u8 {
    let mut crc = 0u8;
    for byte in bytes {
        crc ^= byte;
        for _ in 0..8 {
            crc = (crc << 1) ^ if crc & 0x80 != 0 { 7 } else { 0 };
        }
    }
    crc
}

fn checksum(bytes: &[u8]) -> u16 {
    // host/sacp.cpp adds the odd trailing byte in the low position.
    let (pairs, tail) = bytes.as_chunks::<2>();
    let mut sum: u32 = pairs
        .iter()
        .map(|&pair| u16::from_be_bytes(pair) as u32)
        .sum();
    if let [last] = tail {
        sum += *last as u32;
    }
    while sum > 0xffff {
        sum = (sum & 0xffff) + (sum >> 16);
    }
    !(sum as u16)
}

fn decode(pending: &mut Vec<u8>) -> Option<Frame> {
    let mut p = pending.as_slice();
    let mut result = None;
    while p.len() >= 7 {
        let n = 7 + usize::from(u16::from_le_bytes([p[2], p[3]]));
        if !p.starts_with(&[0xaa, 0x55])
            || p[4] != 1
            || !(15..=MAX).contains(&n)
            || crc8(&p[..6]) != p[6]
        {
            p = &p[1..];
            continue;
        }
        if p.len() < n {
            break;
        }
        if checksum(&p[7..n - 2]) != u16::from_le_bytes([p[n - 2], p[n - 1]]) {
            p = &p[1..];
            continue;
        }
        let (packet, rest) = p.split_at(n);
        p = rest;
        if packet[5] == SCREEN && packet[7] == CONTROLLER && packet[8] <= 1 {
            result = Some(Frame {
                set: packet[11],
                id: packet[12],
                seq: u16::from_le_bytes([packet[9], packet[10]]),
                ack: packet[8] == 1,
                data: packet[13..n - 2].to_vec(),
            });
            break;
        }
    }
    pending.drain(..pending.len() - p.len());
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn controller_reference_vectors() {
        // SacpProtocolTest.kt vectors generated with A400 host/sacp.cpp.
        assert_eq!(
            encode(1, 0x21, 0, false, &[]).unwrap(),
            [
                0xaa, 0x55, 8, 0, 1, 1, 0x7f, 2, 0, 0, 0, 1, 0x21, 0xde, 0xfc
            ]
        );
        assert_eq!(
            encode(1, 0x30, 0x1234, false, &[0]).unwrap(),
            [
                0xaa, 0x55, 9, 0, 1, 1, 0x69, 2, 0, 0x34, 0x12, 1, 0x30, 0, 0xbd, 0xc8
            ]
        );
    }

    #[test]
    fn fragmented_controller_traffic_recovers_after_noise_and_corruption() {
        let outbound = encode(1, 0x30, 0x1234, false, &[0]).unwrap();
        let request = vec![
            0xaa, 0x55, 9, 0, 1, 2, 0x60, 1, 0, 0x34, 0x12, 1, 0x30, 0, 0xbd, 0xc9,
        ];
        let mut bad = request.clone();
        bad[6] ^= 1;
        let mut report = request.clone();
        report[8] = 1;
        report[14] = 0xbc;
        let mut corrupt = report.clone();
        corrupt[13] ^= 1;
        let stream = [vec![0xaa; 17], bad, corrupt, outbound, request, report].concat();
        for split in 0..=stream.len() {
            let mut pending = Vec::new();
            let mut frames = Vec::new();
            for chunk in [&stream[..split], &stream[split..]] {
                pending.extend_from_slice(chunk);
                while let Some(frame) = decode(&mut pending) {
                    frames.push(frame);
                }
            }
            assert_eq!(frames.len(), 2);
            assert!(!frames[0].ack && frames[1].ack);
            assert_eq!(frames[0].seq, 0x1234);
            assert_eq!(frames[1].data, [0]);
        }
    }
}
