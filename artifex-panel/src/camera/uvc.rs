//! Minimal UVC 1.0/1.1 descriptor parser and Linux usbdevfs isochronous streamer.
//! Uses an open usbfs file descriptor obtained from Android's UsbManager.

#[cfg(all(target_os = "android", feature = "machine"))]
use std::ffi::c_void;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct UvcFrame {
    pub format_index: u8,
    pub frame_index: u8,
    pub width: u16,
    pub height: u16,
    pub default_interval: u32,
    pub mjpeg: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct IsoEndpoint {
    pub alt_setting: u8,
    pub ep_addr: u8,
    pub max_packet_size: u16,
}

#[derive(Clone, Debug, Default)]
pub struct UvcLayout {
    pub vc_iface: Option<u8>,
    pub vs_iface: Option<u8>,
    pub camera_terminal_id: Option<u8>,
    pub processing_unit_id: Option<u8>,
    pub frames: Vec<UvcFrame>,
    pub iso_endpoints: Vec<IsoEndpoint>,
}

impl UvcLayout {
    pub fn pick_frame(&self, want_w: u16, want_h: u16) -> Option<&UvcFrame> {
        let mut best: Option<(&UvcFrame, u32)> = None;
        for f in &self.frames {
            if !f.mjpeg {
                continue;
            }
            let dist = (f.width as i32 - want_w as i32).unsigned_abs()
                + (f.height as i32 - want_h as i32).unsigned_abs();
            if best.is_none_or(|(_, d)| dist < d) {
                best = Some((f, dist));
            }
        }
        best.map(|(f, _)| f)
    }

    pub fn pick_alt(&self, max_payload: u32) -> Option<IsoEndpoint> {
        let mut candidates: Vec<IsoEndpoint> = self
            .iso_endpoints
            .iter()
            .copied()
            .filter(|ep| u32::from(ep.max_packet_size) >= max_payload)
            .collect();
        candidates.sort_by_key(|ep| ep.max_packet_size);
        candidates
            .first()
            .copied()
            .or_else(|| self.iso_endpoints.iter().copied().max_by_key(|e| e.max_packet_size))
    }
}

/// Parse standard USB + UVC class-specific descriptors from `UsbDeviceConnection.getRawDescriptors()`.
pub fn parse_descriptors(raw: &[u8]) -> Result<UvcLayout, String> {
    let mut layout = UvcLayout::default();
    let mut pos = 0usize;
    let mut cur_class = 0u8;
    let mut cur_subclass = 0u8;
    let mut cur_iface = 0u8;
    let mut cur_alt = 0u8;
    let mut cur_format: Option<(u8, bool)> = None;

    while pos + 2 <= raw.len() {
        let len = usize::from(raw[pos]);
        if len < 2 || pos + len > raw.len() {
            break;
        }
        let d = &raw[pos..pos + len];
        let dtype = d[1];

        match dtype {
            // INTERFACE descriptor
            0x04 if len >= 9 => {
                cur_iface = d[2];
                cur_alt = d[3];
                cur_class = d[5];
                cur_subclass = d[6];
                if cur_class == 0x0E && cur_subclass == 0x01 && layout.vc_iface.is_none() {
                    layout.vc_iface = Some(cur_iface);
                } else if cur_class == 0x0E && cur_subclass == 0x02 && layout.vs_iface.is_none() {
                    layout.vs_iface = Some(cur_iface);
                }
            }
            // CS_INTERFACE descriptor
            0x24 if len >= 4 && cur_class == 0x0E => {
                let sub = d[2];
                if cur_subclass == 0x01 {
                    match sub {
                        // VC_INPUT_TERMINAL (Camera Terminal wTerminalType == 0x0201)
                        0x02 if len >= 6 => {
                            let ttype = u16::from_le_bytes([d[4], d[5]]);
                            if ttype == 0x0201 {
                                layout.camera_terminal_id = Some(d[3]);
                            }
                        }
                        // VC_PROCESSING_UNIT
                        0x05 => {
                            layout.processing_unit_id = Some(d[3]);
                        }
                        _ => {}
                    }
                } else if cur_subclass == 0x02 && Some(cur_iface) == layout.vs_iface {
                    match sub {
                        // VS_FORMAT_MJPEG
                        0x06 => {
                            cur_format = Some((d[3], true));
                        }
                        // VS_FORMAT_UNCOMPRESSED
                        0x04 => {
                            cur_format = Some((d[3], false));
                        }
                        // VS_FRAME_MJPEG / VS_FRAME_UNCOMPRESSED
                        0x07 | 0x05 if len >= 25 => {
                            if let Some((fmt_idx, is_mjpeg)) = cur_format {
                                let mjpeg = sub == 0x07 && is_mjpeg;
                                let width = u16::from_le_bytes([d[5], d[6]]);
                                let height = u16::from_le_bytes([d[7], d[8]]);
                                let default_interval =
                                    u32::from_le_bytes([d[21], d[22], d[23], d[24]]);
                                layout.frames.push(UvcFrame {
                                    format_index: fmt_idx,
                                    frame_index: d[3],
                                    width,
                                    height,
                                    default_interval,
                                    mjpeg,
                                });
                            }
                        }
                        _ => {}
                    }
                }
            }
            // ENDPOINT descriptor
            0x05 if len >= 7
                && cur_class == 0x0E
                && cur_subclass == 0x02
                && Some(cur_iface) == layout.vs_iface
                && cur_alt > 0 =>
            {
                let ep_addr = d[2];
                let attrs = d[3];
                if (ep_addr & 0x80) != 0 && (attrs & 0x03) == 1 {
                    let raw_mps = u16::from_le_bytes([d[4], d[5]]);
                    let mult = 1 + ((raw_mps >> 11) & 0x03);
                    let max_packet_size = (raw_mps & 0x07FF).saturating_mul(mult);
                    if max_packet_size > 0 {
                        layout.iso_endpoints.push(IsoEndpoint {
                            alt_setting: cur_alt,
                            ep_addr,
                            max_packet_size,
                        });
                    }
                }
            }
            _ => {}
        }
        pos += len;
    }

    if layout.vc_iface.is_none() || layout.vs_iface.is_none() {
        return Err("USB device is missing UVC video control/streaming interfaces".into());
    }
    if layout.frames.is_empty() || layout.iso_endpoints.is_empty() {
        return Err("UVC camera exposes no supported MJPEG frames or isochronous endpoints".into());
    }
    Ok(layout)
}

#[cfg(all(target_os = "android", feature = "machine"))]
pub mod stream {
    use super::*;
    use crate::camera::{BRIGHTNESS, CameraConfig, EXPOSURE, WHITE_BALANCE};
    use std::sync::atomic::{AtomicBool, Ordering};

    const USBDEVFS_URB_TYPE_ISO: u8 = 0;
    const USBDEVFS_URB_ISO_ASAP: u32 = 0x02;

    const fn ioc(dir: u32, ty: u8, nr: u8, size: usize) -> libc::c_int {
        ((dir << 30) | ((size as u32) << 16) | ((ty as u32) << 8) | (nr as u32)) as libc::c_int
    }

    #[repr(C)]
    struct UsbdevfsCtrlTransfer {
        b_request_type: u8,
        b_request: u8,
        w_value: u16,
        w_index: u16,
        w_length: u16,
        timeout: u32,
        data: *mut c_void,
    }

    #[repr(C)]
    struct UsbdevfsSetInterface {
        interface: u32,
        altsetting: u32,
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct UsbdevfsIsoPacketDesc {
        length: u32,
        actual_length: u32,
        status: u32,
    }

    const PKTS_PER_URB: usize = 32;
    const NUM_URBS: usize = 8;

    #[repr(C)]
    struct UsbdevfsUrbHeader {
        typ: u8,
        endpoint: u8,
        status: i32,
        flags: u32,
        buffer: *mut c_void,
        buffer_length: i32,
        actual_length: i32,
        start_frame: i32,
        number_of_packets: i32,
        error_count: i32,
        signr: u32,
        usercontext: *mut c_void,
    }

    #[repr(C)]
    struct IsoUrb {
        hdr: UsbdevfsUrbHeader,
        pkts: [UsbdevfsIsoPacketDesc; PKTS_PER_URB],
    }

    #[repr(C)]
    struct UsbdevfsIoctl {
        ifno: i32,
        ioctl_code: i32,
        data: *mut c_void,
    }

    const USBDEVFS_CONTROL: libc::c_int =
        ioc(3, b'U', 0, std::mem::size_of::<UsbdevfsCtrlTransfer>());
    const USBDEVFS_SETINTERFACE: libc::c_int =
        ioc(2, b'U', 4, std::mem::size_of::<UsbdevfsSetInterface>());
    const USBDEVFS_SUBMITURB: libc::c_int =
        ioc(2, b'U', 10, std::mem::size_of::<UsbdevfsUrbHeader>());
    const USBDEVFS_DISCARDURB: libc::c_int = ioc(0, b'U', 11, 0);
    const USBDEVFS_REAPURBNDELAY: libc::c_int =
        ioc(1, b'U', 13, std::mem::size_of::<*mut c_void>());
    const USBDEVFS_CLAIMINTERFACE: libc::c_int = ioc(2, b'U', 15, std::mem::size_of::<u32>());
    const USBDEVFS_RELEASEINTERFACE: libc::c_int = ioc(2, b'U', 16, std::mem::size_of::<u32>());
    const USBDEVFS_IOCTL: libc::c_int = ioc(3, b'U', 18, std::mem::size_of::<UsbdevfsIoctl>());
    const USBDEVFS_DISCONNECT: libc::c_int = ioc(0, b'U', 22, 0);

    pub fn claim_interfaces(fd: i32, layout: &UvcLayout) -> Result<(), String> {
        for iface in [layout.vc_iface, layout.vs_iface].into_iter().flatten() {
            let mut cmd = UsbdevfsIoctl {
                ifno: i32::from(iface),
                ioctl_code: USBDEVFS_DISCONNECT,
                data: std::ptr::null_mut(),
            };
            unsafe {
                libc::ioctl(fd, USBDEVFS_IOCTL, &mut cmd);
            }
            let mut n = u32::from(iface);
            let rc = unsafe { libc::ioctl(fd, USBDEVFS_CLAIMINTERFACE, &mut n) };
            if rc < 0 {
                return Err(format!(
                    "USB claim interface {iface} failed: {}",
                    std::io::Error::last_os_error()
                ));
            }
        }
        Ok(())
    }

    pub fn release_interfaces(fd: i32, layout: &UvcLayout) {
        for iface in [layout.vs_iface, layout.vc_iface].into_iter().flatten() {
            let mut n = u32::from(iface);
            unsafe {
                libc::ioctl(fd, USBDEVFS_RELEASEINTERFACE, &mut n);
            }
        }
    }

    fn ctrl_transfer(
        fd: i32,
        req_type: u8,
        req: u8,
        value: u16,
        index: u16,
        data: &mut [u8],
    ) -> Result<usize, String> {
        let mut xfer = UsbdevfsCtrlTransfer {
            b_request_type: req_type,
            b_request: req,
            w_value: value,
            w_index: index,
            w_length: data.len() as u16,
            timeout: 1000,
            data: data.as_mut_ptr().cast(),
        };
        let rc = unsafe { libc::ioctl(fd, USBDEVFS_CONTROL, &mut xfer) };
        if rc < 0 {
            Err(format!(
                "USB control 0x{req:02x}/0x{value:04x} failed: {}",
                std::io::Error::last_os_error()
            ))
        } else {
            Ok(rc as usize)
        }
    }

    fn set_interface(fd: i32, iface: u8, alt: u8) -> Result<(), String> {
        let mut si = UsbdevfsSetInterface {
            interface: u32::from(iface),
            altsetting: u32::from(alt),
        };
        let rc = unsafe { libc::ioctl(fd, USBDEVFS_SETINTERFACE, &mut si) };
        if rc < 0 {
            Err(format!(
                "USB set_interface({iface}, {alt}) failed: {}",
                std::io::Error::last_os_error()
            ))
        } else {
            Ok(())
        }
    }

    pub fn apply_controls(fd: i32, layout: &UvcLayout, cfg: &CameraConfig) {
        let Some(vc) = layout.vc_iface else { return };
        if let Some(pu) = layout.processing_unit_id {
            let w_index = (u16::from(pu) << 8) | u16::from(vc);
            // PU_BRIGHTNESS_CONTROL (0x02): i16 LE
            let b = BRIGHTNESS[usize::from(cfg.brightness).min(BRIGHTNESS.len() - 1)];
            let mut b_bytes = b.to_le_bytes();
            let _ = ctrl_transfer(fd, 0x21, 0x01, 0x0200, w_index, &mut b_bytes);

            // PU_POWER_LINE_FREQUENCY_CONTROL (0x05): u8 (0=Off, 1=50Hz, 2=60Hz)
            let mut fl = [cfg.flicker.min(2)];
            let _ = ctrl_transfer(fd, 0x21, 0x01, 0x0500, w_index, &mut fl);

            // PU_WHITE_BALANCE_TEMPERATURE_AUTO_CONTROL (0x0B) + TEMP (0x0A)
            let wb_kelvin = WHITE_BALANCE[usize::from(cfg.white_balance).min(WHITE_BALANCE.len() - 1)].0;
            let mut wb_auto = [u8::from(wb_kelvin == 0)];
            let _ = ctrl_transfer(fd, 0x21, 0x01, 0x0B00, w_index, &mut wb_auto);
            if wb_kelvin > 0 {
                let mut wb_val = wb_kelvin.to_le_bytes();
                let _ = ctrl_transfer(fd, 0x21, 0x01, 0x0A00, w_index, &mut wb_val);
            }
        }
        if let Some(ct) = layout.camera_terminal_id {
            let w_index = (u16::from(ct) << 8) | u16::from(vc);
            // CT_AE_MODE_CONTROL (0x02): 8 = Aperture Priority (Auto), 1 = Manual
            let exp_val = EXPOSURE[usize::from(cfg.exposure).min(EXPOSURE.len() - 1)].0;
            let mut ae_mode = [if exp_val == 0 { 8 } else { 1 }];
            let _ = ctrl_transfer(fd, 0x21, 0x01, 0x0200, w_index, &mut ae_mode);
            if exp_val > 0 {
                let mut exp_bytes = exp_val.to_le_bytes();
                let _ = ctrl_transfer(fd, 0x21, 0x01, 0x0400, w_index, &mut exp_bytes);
            }
        }
    }

    /// Negotiate UVC MJPEG stream and pump completed JPEG frames into `on_frame` until
    /// `stop` is set or `recheck_controls` returns `true` (resolution change / stop).
    pub fn stream_mjpeg(
        fd: i32,
        layout: &UvcLayout,
        want_w: u16,
        want_h: u16,
        stop: &AtomicBool,
        mut poll_controls: impl FnMut(i32, &UvcLayout) -> bool,
        mut on_frame: impl FnMut(&[u8]),
    ) -> Result<(), String> {
        let vs = layout.vs_iface.ok_or("Missing VS interface")?;
        let frame = layout
            .pick_frame(want_w, want_h)
            .ok_or("No MJPEG frame available")?;

        let _ = set_interface(fd, vs, 0);

        let mut probe = [0u8; 26];
        probe[0..2].copy_from_slice(&1u16.to_le_bytes()); // bmHint: dwFrameInterval
        probe[2] = frame.format_index;
        probe[3] = frame.frame_index;
        let interval = if frame.default_interval > 0 {
            frame.default_interval
        } else {
            333_333
        };
        probe[4..8].copy_from_slice(&interval.to_le_bytes());

        // VS_PROBE_CONTROL SET_CUR -> GET_CUR -> VS_COMMIT_CONTROL SET_CUR
        ctrl_transfer(fd, 0x21, 0x01, 0x0100, u16::from(vs), &mut probe)?;
        ctrl_transfer(fd, 0xA1, 0x81, 0x0100, u16::from(vs), &mut probe)?;
        ctrl_transfer(fd, 0x21, 0x01, 0x0200, u16::from(vs), &mut probe)?;

        let max_payload = u32::from_le_bytes([probe[22], probe[23], probe[24], probe[25]]);
        let ep = layout
            .pick_alt(max_payload)
            .ok_or("No matching isochronous alt setting")?;
        set_interface(fd, vs, ep.alt_setting)?;

        let pkt_size = usize::from(ep.max_packet_size);
        let buf_len = pkt_size * PKTS_PER_URB;
        let mut buffers: Vec<Vec<u8>> = (0..NUM_URBS).map(|_| vec![0u8; buf_len]).collect();
        let mut urbs: Vec<Box<IsoUrb>> = (0..NUM_URBS)
            .map(|i| {
                Box::new(IsoUrb {
                    hdr: UsbdevfsUrbHeader {
                        typ: USBDEVFS_URB_TYPE_ISO,
                        endpoint: ep.ep_addr,
                        status: 0,
                        flags: USBDEVFS_URB_ISO_ASAP,
                        buffer: buffers[i].as_mut_ptr().cast(),
                        buffer_length: buf_len as i32,
                        actual_length: 0,
                        start_frame: 0,
                        number_of_packets: PKTS_PER_URB as i32,
                        error_count: 0,
                        signr: 0,
                        usercontext: i as *mut c_void,
                    },
                    pkts: [UsbdevfsIsoPacketDesc {
                        length: pkt_size as u32,
                        actual_length: 0,
                        status: 0,
                    }; PKTS_PER_URB],
                })
            })
            .collect();

        let mut in_flight = [false; NUM_URBS];
        for i in 0..NUM_URBS {
            let rc = unsafe { libc::ioctl(fd, USBDEVFS_SUBMITURB, &mut *urbs[i] as *mut IsoUrb) };
            if rc == 0 {
                in_flight[i] = true;
            }
        }
        if !in_flight.iter().any(|&v| v) {
            let _ = set_interface(fd, vs, 0);
            return Err(format!(
                "Failed to submit USB isochronous URBs: {}",
                std::io::Error::last_os_error()
            ));
        }

        let mut frame_buf: Vec<u8> = Vec::with_capacity(256 * 1024);
        let mut last_fid: Option<u8> = None;
        let mut frame_err = false;
        let mut result = Ok(());

        while !stop.load(Ordering::Relaxed) {
            if poll_controls(fd, layout) {
                break;
            }
            let mut pfd = libc::pollfd {
                fd,
                events: libc::POLLOUT,
                revents: 0,
            };
            let pr = unsafe { libc::poll(&mut pfd, 1, 50) };
            if pr < 0 {
                let err = std::io::Error::last_os_error();
                if err.kind() == std::io::ErrorKind::Interrupted {
                    continue;
                }
                result = Err(format!("USB poll failed: {err}"));
                break;
            }
            if (pfd.revents & (libc::POLLERR | libc::POLLHUP | libc::POLLNVAL)) != 0 {
                result = Err("Camera disconnected".into());
                break;
            }
            if pr == 0 {
                continue;
            }

            loop {
                let mut reaped: *mut IsoUrb = std::ptr::null_mut();
                let rc = unsafe { libc::ioctl(fd, USBDEVFS_REAPURBNDELAY, &mut reaped) };
                if rc < 0 {
                    let errno = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
                    if errno == libc::EAGAIN {
                        break;
                    }
                    result = Err(format!("USB reap failed (errno {errno})"));
                    break;
                }
                if reaped.is_null() {
                    break;
                }
                let idx = unsafe { (*reaped).hdr.usercontext as usize };
                if idx >= NUM_URBS {
                    continue;
                }
                in_flight[idx] = false;

                let urb_status = unsafe { (*reaped).hdr.status };
                if urb_status == -libc::ENODEV || urb_status == -libc::ESHUTDOWN {
                    result = Err("Camera disconnected".into());
                    break;
                }

                // Process isochronous packets in this URB
                let buf = &buffers[idx];
                let pkts = &urbs[idx].pkts;
                for (pi, pkt) in pkts.iter().enumerate() {
                    let alen = pkt.actual_length as usize;
                    if pkt.status != 0 || alen < 2 {
                        continue;
                    }
                    let base = pi * pkt_size;
                    if base + alen > buf.len() {
                        continue;
                    }
                    let data = &buf[base..base + alen];
                    let hdr_len = usize::from(data[0]);
                    if hdr_len < 2 || hdr_len > alen {
                        continue;
                    }
                    let flags = data[1];
                    let fid = flags & 0x01;
                    let eof = (flags & 0x02) != 0;
                    let err_flag = (flags & 0x40) != 0;

                    if last_fid.is_some_and(|prev| prev != fid) {
                        if !frame_err && frame_buf.len() >= 128 && frame_buf[0] == 0xFF && frame_buf[1] == 0xD8 {
                            on_frame(&frame_buf);
                        }
                        frame_buf.clear();
                        frame_err = false;
                    }
                    last_fid = Some(fid);

                    if err_flag {
                        frame_err = true;
                    } else if hdr_len < alen && frame_buf.len() + (alen - hdr_len) <= 1_500_000 {
                        frame_buf.extend_from_slice(&data[hdr_len..alen]);
                    }

                    if eof {
                        if !frame_err && frame_buf.len() >= 128 && frame_buf[0] == 0xFF && frame_buf[1] == 0xD8 {
                            on_frame(&frame_buf);
                        }
                        frame_buf.clear();
                        frame_err = false;
                        last_fid = None;
                    }
                }

                if !stop.load(Ordering::Relaxed) {
                    urbs[idx].hdr.status = 0;
                    urbs[idx].hdr.actual_length = 0;
                    urbs[idx].hdr.error_count = 0;
                    for p in &mut urbs[idx].pkts {
                        p.length = pkt_size as u32;
                        p.actual_length = 0;
                        p.status = 0;
                    }
                    let sr = unsafe {
                        libc::ioctl(fd, USBDEVFS_SUBMITURB, &mut *urbs[idx] as *mut IsoUrb)
                    };
                    if sr == 0 {
                        in_flight[idx] = true;
                    }
                }
            }
            if result.is_err() {
                break;
            }
        }

        // Discard and reap any remaining URBs cleanly before releasing interface.
        for i in 0..NUM_URBS {
            if in_flight[i] {
                unsafe {
                    libc::ioctl(fd, USBDEVFS_DISCARDURB, &mut *urbs[i] as *mut IsoUrb);
                }
            }
        }
        let mut reaped: *mut IsoUrb = std::ptr::null_mut();
        for _ in 0..NUM_URBS {
            let rc = unsafe { libc::ioctl(fd, USBDEVFS_REAPURBNDELAY, &mut reaped) };
            if rc < 0 {
                break;
            }
        }
        let _ = set_interface(fd, vs, 0);
        result
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_uvc_mjpeg_layout_and_picks_best_frame_and_alt() {
        let mut raw = Vec::new();
        // VC interface 0
        raw.extend_from_slice(&[9, 0x04, 0, 0, 1, 0x0E, 0x01, 0, 0]);
        // Camera Terminal ID 1
        raw.extend_from_slice(&[8, 0x24, 0x02, 1, 0x01, 0x02, 0, 0]);
        // Processing Unit ID 2
        raw.extend_from_slice(&[6, 0x24, 0x05, 2, 1, 0]);
        // VS interface 1 alt 0
        raw.extend_from_slice(&[9, 0x04, 1, 0, 0, 0x0E, 0x02, 0, 0]);
        // VS_FORMAT_MJPEG index 1
        raw.extend_from_slice(&[11, 0x24, 0x06, 1, 2, 1, 1, 0, 0, 0, 0]);
        // VS_FRAME_MJPEG index 1: 1280x720
        let mut f1 = [0u8; 26];
        f1[0] = 26;
        f1[1] = 0x24;
        f1[2] = 0x07;
        f1[3] = 1;
        f1[5..7].copy_from_slice(&1280u16.to_le_bytes());
        f1[7..9].copy_from_slice(&720u16.to_le_bytes());
        f1[21..25].copy_from_slice(&333_333u32.to_le_bytes());
        raw.extend_from_slice(&f1);
        // VS_FRAME_MJPEG index 2: 1920x1080
        let mut f2 = f1;
        f2[3] = 2;
        f2[5..7].copy_from_slice(&1920u16.to_le_bytes());
        f2[7..9].copy_from_slice(&1080u16.to_le_bytes());
        raw.extend_from_slice(&f2);
        // VS interface 1 alt 3 with ISO IN ep 0x81, 1024*3 = 3072 bytes
        raw.extend_from_slice(&[9, 0x04, 1, 3, 1, 0x0E, 0x02, 0, 0]);
        let mps: u16 = 1024 | (2 << 11);
        let [lo, hi] = mps.to_le_bytes();
        raw.extend_from_slice(&[7, 0x05, 0x81, 0x05, lo, hi, 1]);

        let layout = parse_descriptors(&raw).unwrap();
        assert_eq!(layout.vc_iface, Some(0));
        assert_eq!(layout.vs_iface, Some(1));
        assert_eq!(layout.camera_terminal_id, Some(1));
        assert_eq!(layout.processing_unit_id, Some(2));
        let picked = layout.pick_frame(1920, 1080).unwrap();
        assert_eq!((picked.width, picked.height, picked.frame_index), (1920, 1080, 2));
        let alt = layout.pick_alt(3000).unwrap();
        assert_eq!((alt.alt_setting, alt.ep_addr, alt.max_packet_size), (3, 0x81, 3072));
    }
}
