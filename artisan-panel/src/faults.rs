//! Decode Snapmaker Artisan SACP set 0x04 controller fault notifications and inventories.
#![cfg_attr(not(feature = "machine"), allow(dead_code))]

const INVENTORY_VERSION: u8 = 0xf1;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct MachineFault {
    pub level: u8,
    pub owner: u16,
    pub code: u8,
}

fn read_fault(bytes: &[u8]) -> Option<(MachineFault, &[u8])> {
    let &[level, lo, hi, code, ref rest @ ..] = bytes else {
        return None;
    };
    Some((
        MachineFault {
            level,
            owner: u16::from_le_bytes([lo, hi]),
            code,
        },
        rest,
    ))
}

fn read_bans(bytes: &[u8]) -> Option<(&[u8], &[u8])> {
    let &[count, ref rest @ ..] = bytes else {
        return None;
    };
    let n = usize::from(count);
    (rest.len() >= n).then(|| rest.split_at(n))
}

pub(crate) fn fault_title(owner: u16, code: u8) -> Option<&'static str> {
    match owner {
        2050 => match code {
            1 => Some("Toolhead not detected"),
            2 => Some("Machine model unknown"),
            3 => Some("Controller overheated"),
            4 => Some("Controller settings missing"),
            5 => Some("Homing failed"),
            6 => Some("Toolhead change detected"),
            7 => Some("System power fault"),
            8 => Some("Motion power fault"),
            9 => Some("Power loss reported"),
            10 => Some("Input shaping error"),
            _ => None,
        },
        516 => match code {
            1 => Some("Linear module disconnected"),
            2 => Some("No linear module detected"),
            3 => Some("X axis not detected"),
            4 => Some("Y axis not detected"),
            5 => Some("Z axis not detected"),
            6 => Some("Z axis reached lowest limit"),
            _ => None,
        },
        1 => match code {
            1 => Some("Spindle stalled"),
            7 => Some("Toolhead plugged into wrong socket"),
            8 => Some("Toolhead disconnected"),
            _ => None,
        },
        15 => match code {
            1 => Some("Spindle stalled"),
            2 => Some("CNC motor protection triggered"),
            3 => Some("CNC motor overcurrent"),
            4 => Some("CNC driver board overheated"),
            5 => Some("Spindle overheated"),
            6 => Some("Abnormal spindle voltage"),
            7 => Some("Toolhead plugged into wrong socket"),
            8 => Some("Toolhead disconnected"),
            _ => None,
        },
        6 => (code == 1).then_some("Rotary module plugged into wrong socket"),
        2 | 14 | 19 | 20 | 23 => match code {
            1 => Some("Toolhead orientation sensor fault"),
            2 => Some("Laser emitter overheated"),
            3 => Some("Toolhead tilted"),
            4 => Some("Laser emitter fault"),
            5 => Some("Laser cooling fault"),
            6 => Some("Visible flames detected"),
            9 => Some("Laser emitter temperature too low"),
            10 => Some("Laser control board overheated"),
            11 => Some("Toolhead plugged into wrong socket"),
            12 => Some("Toolhead disconnected"),
            13 => Some("Enclosure not detected"),
            _ => None,
        },
        0 | 13 => match code {
            1 => Some("Left nozzle heating fault"),
            2 => Some("Right nozzle heating fault"),
            3 => Some("Left nozzle temperature control fault"),
            4 => Some("Right nozzle temperature control fault"),
            5 => Some("Left nozzle temperature too low (MINTEMP)"),
            6 => Some("Right nozzle temperature too low (MINTEMP)"),
            7 => Some("Left nozzle overheated (MAXTEMP)"),
            8 => Some("Right nozzle overheated (MAXTEMP)"),
            9 => Some("Toolhead disconnected"),
            10 => Some("Hotend fault"),
            11 => Some("Filament runout"),
            12 => Some("Calibration sensor triggered unexpectedly"),
            13 => Some("Calibration failed"),
            14 => Some("Toolhead plugged into wrong socket"),
            15 => Some("Right extruder failed to home"),
            16 => Some("Toolhead communication fault"),
            17 | 18 => Some("Extruder remains pushed up"),
            _ => None,
        },
        515 => match code {
            1 | 2 => Some("Bed heating fault"),
            3 | 4 => Some("Bed temperature control fault"),
            5 | 6 => Some("Bed temperature too low"),
            7 | 8 => Some("Bed overheated"),
            9 => Some("Toolhead and platform mismatch"),
            10 => Some("Heated bed not detected"),
            11 => Some("Bed self-test failed"),
            _ => None,
        },
        17 => match code {
            1 => Some("Filament dryer overheated"),
            2 => Some("Dryer heating paused"),
            3 => Some("Filament dryer disconnected"),
            _ => None,
        },
        5 | 16 => (code == 1).then_some("Enclosure disconnected"),
        7 => (code == 1).then_some("Air purifier disconnected"),
        _ => None,
    }
}

pub(crate) fn restriction_name(index: u8) -> Option<&'static str> {
    match index {
        0 => Some("Motion power"),
        1 => Some("Toolhead power"),
        2 => Some("Motor power"),
        3 => Some("Accessory power"),
        4 => Some("Bed power"),
        5 => Some("Touchscreen power"),
        8 => Some("Movement"),
        9 => Some("Job execution"),
        10 => Some("Hot end heating"),
        11 => Some("Bed heating"),
        12 => Some("Laser output"),
        13 => Some("Spindle operation"),
        14 => Some("Homing"),
        _ => None,
    }
}

fn format_fault(fault: MachineFault) -> String {
    match fault_title(fault.owner, fault.code) {
        Some(title) => title.to_owned(),
        None => format!("Controller fault (module {}, code {})", fault.owner, fault.code),
    }
}

fn format_restrictions(bans: &[u8]) -> String {
    let names: Vec<String> = bans
        .iter()
        .map(|&b| {
            restriction_name(b)
                .map(str::to_owned)
                .unwrap_or_else(|| format!("restriction {b}"))
        })
        .collect();
    names.join(", ")
}

/// Decode a SACP (set 0x04, id 0x00) FaultNotification::Raised payload.
pub(crate) fn describe_raised(data: &[u8]) -> String {
    let Some((fault, rest)) = read_fault(data) else {
        return format!("Controller fault ({data:02x?})");
    };
    let Some((bans, &[])) = read_bans(rest) else {
        return format_fault(fault);
    };
    let title = format_fault(fault);
    if bans.is_empty() {
        title
    } else {
        format!("{title} (blocked: {})", format_restrictions(bans))
    }
}

/// Returns true if a SACP (set 0x04, id 0x01) FaultNotification::Cleared payload
/// reports zero remaining restrictions.
pub(crate) fn cleared_has_no_restrictions(data: &[u8]) -> bool {
    let Some(&[count, ref rest @ ..]) = Some(data).filter(|d| !d.is_empty()) else {
        return false;
    };
    let faults_len = usize::from(count) * 4;
    if rest.len() < faults_len {
        return false;
    }
    matches!(read_bans(&rest[faults_len..]), Some((&[], &[])))
}

/// Decode a SACP (set 0x04, id 0x02) versioned fault inventory response.
/// Returns:
/// - `Ok(None)` when the inventory is versioned and has no active restrictions or fatal faults.
///   (Level-0 warnings with zero restrictions, such as `FDM_EXCEP_STA_HEATING_FAILED_E0`,
///   still surface via live notifications but do not require a controller reboot after dismissal.)
/// - `Ok(Some(message))` when restrictions or fatal (`level > 0`) faults are active.
/// - `Err(())` when the reply is not a valid Reloaded versioned inventory.
pub(crate) fn describe_inventory(data: &[u8]) -> Result<Option<String>, ()> {
    let &[0, INVENTORY_VERSION, fault_count, ref rest @ ..] = data else {
        return Err(());
    };
    let mut cursor = rest;
    let mut faults = Vec::with_capacity(usize::from(fault_count));
    for _ in 0..fault_count {
        let (fault, next) = read_fault(cursor).ok_or(())?;
        faults.push(fault);
        cursor = next;
    }
    let (bans, tail) = read_bans(cursor).ok_or(())?;
    if !tail.is_empty() {
        return Err(());
    }
    let has_fatal = faults.iter().any(|f| f.level > 0);
    if bans.is_empty() && !has_fatal {
        return Ok(None);
    }
    if faults.is_empty() {
        return Ok(Some(format!(
            "Controller restriction active: {}",
            format_restrictions(bans)
        )));
    }
    let joined = faults
        .iter()
        .map(|&f| format_fault(f))
        .collect::<Vec<_>>()
        .join(" · ");
    if bans.is_empty() {
        Ok(Some(joined))
    } else {
        Ok(Some(format!(
            "{joined} (blocked: {})",
            format_restrictions(bans)
        )))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decodes_left_nozzle_heating_fault() {
        assert_eq!(
            describe_raised(&[0x00, 0x0d, 0x00, 0x01, 0x00]),
            "Left nozzle heating fault"
        );
    }

    #[test]
    fn decodes_inventory_clean_and_faulted() {
        assert_eq!(describe_inventory(&[0, 0xf1, 0, 0]), Ok(None));
        // Level-0 warning with zero restrictions does not lock controls after dismissal.
        assert_eq!(
            describe_inventory(&[0, 0xf1, 1, 0, 0x0d, 0x00, 1, 0]),
            Ok(None)
        );
        // Active restriction or level > 0 fault blocks controls with a readable message.
        assert_eq!(
            describe_inventory(&[0, 0xf1, 1, 0, 0x0d, 0x00, 1, 1, 10]),
            Ok(Some(
                "Left nozzle heating fault (blocked: Hot end heating)".into()
            ))
        );
        assert_eq!(
            describe_inventory(&[0, 0xf1, 1, 1, 0x0d, 0x00, 10, 0]),
            Ok(Some("Hotend fault".into()))
        );
        assert_eq!(describe_inventory(&[0, 0, 0]), Err(()));
    }

    #[test]
    fn detects_cleared_without_restrictions() {
        assert!(cleared_has_no_restrictions(&[1, 0, 0x0d, 0, 1, 0]));
        assert!(!cleared_has_no_restrictions(&[1, 0, 0x0d, 0, 1, 1, 10]));
    }
}
