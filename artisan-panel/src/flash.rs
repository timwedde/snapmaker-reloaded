//! Blocking A400 application transfer. The caller owns the UART exclusively,
//! verifies the signed image, interlocks the machine and journals before START.
use crate::sacp::{Frame, Link};
use std::time::{Duration, Instant};

#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct Product {
    pub serial: u32,
    pub version: String,
    pub bootloader: bool,
    pub hardware: u8,
}

pub(crate) fn product(data: &[u8]) -> Option<Product> {
    let &[0, 3, hardware, a, b, c, d, lo, hi, ref tail @ ..] = data else {
        return None;
    };
    let serial = u32::from_le_bytes([a, b, c, d]);
    let (version, production) = tail.split_at_checked(u16::from_le_bytes([lo, hi]) as usize)?;
    let &[lo, hi, ref text @ ..] = production else {
        return None;
    };
    if matches!(serial, 0 | u32::MAX) || text.len() != u16::from_le_bytes([lo, hi]) as usize {
        return None;
    }
    let version = str::from_utf8(version).ok()?;
    let number = |s: &str| !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit());
    let mut parts = version.strip_prefix(['V', 'v'])?.splitn(2, '-');
    let mut digits = parts.next()?.split('.');
    if !(0..3).all(|_| digits.next().is_some_and(number)) || digits.next().is_some() {
        return None;
    }
    let bootloader = match parts.next() {
        Some("boot") if hardware == 255 => true,
        Some(build) if !number(build) => return None,
        _ => false,
    };
    Some(Product {
        serial,
        version: version.into(),
        bootloader,
        hardware,
    })
}

fn poll(
    link: &mut Link,
    deadline: Instant,
    accept: impl Fn(&Frame) -> bool,
) -> Result<Option<Frame>, String> {
    while let Some(left) = deadline.checked_duration_since(Instant::now()) {
        let Some(frame) = link.recv(left)? else { break };
        if accept(&frame) {
            return Ok(Some(frame));
        }
    }
    Ok(None)
}

/// A probe can hold the bootloader at startup. Only use on a known Artisan.
pub(crate) fn identify(link: &mut Link) -> Result<Product, String> {
    let seq = link.probe_product()?;
    let reply = poll(link, Instant::now() + Duration::from_secs(4), |f| {
        f.ack && (f.set, f.id, f.seq) == (1, 0x21, seq)
    })?
    .ok_or("Controller identification timed out")?;
    product(&reply.data)
        .ok_or_else(|| "Unrecognized Artisan controller or invalid serial number".into())
}

fn next(
    link: &mut Link,
    deadline: Instant,
    seconds: u64,
    accept: impl Fn(&Frame) -> bool,
) -> Result<Frame, String> {
    let until = deadline.min(Instant::now() + Duration::from_secs(seconds));
    let frame = poll(link, until, |f| {
        f.set == 0xad && (f.id == 0x10 || accept(f))
    })?
    .ok_or("Controller update timed out")?;
    if frame.id == 0x10 {
        return Err(format!("Controller update error {:?}", frame.data));
    }
    Ok(frame)
}

#[derive(Default)]
struct Chunks {
    confirmed: usize,
    sent: usize,
    attempts: u8,
}

impl Chunks {
    fn reply(&mut self, body: &[u8], request: &[u8]) -> Result<Vec<u8>, String> {
        let &[a, b, c, d, lo, hi] = request else {
            return Err("Malformed firmware request".into());
        };
        let offset = u32::from_le_bytes([a, b, c, d]) as usize;
        let capacity = u16::from_le_bytes([lo, hi]) as usize;
        // A request confirms the preceding bytes. Partial writes may advance
        // inside the last chunk, but cannot skip or rewind confirmed storage.
        if !(self.confirmed..=self.sent).contains(&offset)
            || offset >= body.len()
            || !(1..=2000).contains(&capacity)
        {
            return Err("Invalid firmware offset or capacity".into());
        }
        if offset != self.confirmed {
            self.attempts = 0;
        }
        if self.attempts >= 10 {
            return Err("Controller exceeded firmware retry limit".into());
        }
        self.attempts += 1;
        self.confirmed = offset;
        self.sent = body.len().min(offset + capacity);
        let mut reply = Vec::with_capacity(7 + self.sent - offset);
        reply.push(0);
        reply.extend_from_slice(&request[..4]);
        reply.extend(((self.sent - offset) as u16).to_le_bytes());
        reply.extend_from_slice(&body[offset..self.sent]);
        Ok(reply)
    }
}

/// Success still requires reconnecting and verifying the running application.
pub(crate) fn transfer(
    link: &mut Link,
    expected: &Product,
    image: &[u8],
    mut progress: impl FnMut(u8),
) -> Result<(), String> {
    if !(256 + 10..=256 + 448 * 1024).contains(&image.len()) {
        return Err("Invalid A400 application size".into());
    }
    let (header, body) = image.split_at(256);
    let mut start = [0; 258];
    start[..2].copy_from_slice(&256_u16.to_le_bytes());
    start[2..].copy_from_slice(header);
    if identify(link)? != *expected {
        return Err(
            "Controller identity, version or mode changed. Reconnect before updating.".into(),
        );
    }
    let deadline = Instant::now() + Duration::from_secs(300);
    // START can erase the application even before its ACK. Never retransmit.
    let seq = link.send(0xad, 1, &start)?;
    progress(0);
    let ack = next(link, deadline, 15, |f| f.ack && f.id == 1 && f.seq == seq)?;
    if ack.data != [0] {
        return Err(format!("Controller rejected update start {:?}", ack.data));
    }
    let mut chunks = Chunks::default();
    let mut percent = 0;
    loop {
        let seconds = if chunks.sent == 0 { 20 } else { 12 };
        let frame = next(link, deadline, seconds, |f| !f.ack && matches!(f.id, 2 | 3))?;
        if frame.id == 3 {
            let [result] = frame.data[..] else {
                return Err("Malformed firmware result".into());
            };
            if result == 0 && chunks.sent != body.len() {
                return Err("Premature controller update completion".into());
            }
            // ACK receipt even when the bootloader reports a checksum failure.
            link.ack(&frame, &[0])?;
            if result != 0 {
                return Err(format!(
                    "Controller firmware verification failed (code {result})"
                ));
            }
            break;
        }
        link.ack(&frame, &chunks.reply(body, &frame.data)?)?;
        let confirmed = (100 * chunks.confirmed / body.len()) as u8;
        if confirmed > percent {
            percent = confirmed;
            progress(percent);
        }
    }
    // A lost END ACK triggers another request after one second. Stay quiet
    // during the bootloader's verification and jump unless it repeats END.
    let until = Instant::now() + Duration::from_secs(2);
    while let Some(frame) = poll(link, until, |f| f.set == 0xad && !f.ack)? {
        if frame.id != 3 || frame.data != [0] {
            return Err("Controller did not complete update".into());
        }
        link.ack(&frame, &[0])?;
    }
    progress(100);
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_a400_boot_signature_allows_recovery() {
        let mut reply = b"\0\x03\xff\x2b\x02\0\0\x0b\0v1.0.0-boot\x04\0TEST".to_vec();
        let loader = product(&reply).unwrap();
        assert!(loader.bootloader);
        assert_eq!(loader.serial, 555);
        reply[2] = 1;
        assert!(product(&reply).is_none());
        reply[9..20].copy_from_slice(b"V2.3.3-1210");
        assert!(!product(&reply).unwrap().bootloader);
        reply[1] = 4;
        assert!(product(&reply).is_none());
        reply[1] = 3;
        reply[3..7].fill(0xff);
        assert!(product(&reply).is_none());
    }

    #[test]
    fn partial_writes_can_retry_but_never_skip_rewind_or_loop() {
        let mut chunks = Chunks::default();
        let mut body = [0; 2010];
        body[1999..].fill(7);
        let mut request = |offset: u32, capacity: u16| {
            let mut data = [0; 6];
            data[..4].copy_from_slice(&offset.to_le_bytes());
            data[4..].copy_from_slice(&capacity.to_le_bytes());
            chunks.reply(&body, &data)
        };
        assert!(request(1, 2000).is_err());
        assert!(request(0, 0).is_err());
        assert!(request(0, 2001).is_err());
        let first = request(0, 2000).unwrap();
        assert_eq!(&first[7..], &body[..2000]);
        assert_eq!(request(0, 2000).unwrap(), first);
        assert!(request(2001, 2000).is_err());
        let tail = request(1999, 2000).unwrap();
        assert_eq!(&tail[..7], &[0, 0xcf, 7, 0, 0, 11, 0]);
        assert_eq!(&tail[7..], &body[1999..]);
        assert!(request(1998, 2000).is_err());
        assert!(request(2010, 2000).is_err());
        for _ in 1..10 {
            assert_eq!(request(1999, 2000).unwrap(), tail);
        }
        assert!(request(1999, 2000).is_err());
    }
}
