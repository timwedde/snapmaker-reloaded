//! Remote jobs need a full validation pass and a zone choice. Keep this out of
//! both the local fast preview and the controller's parallel stream preparation.
use super::{Info, error, metadata, read_block, revision, scan_rows, source};
use std::path::Path;

/// The outer result validates the upload. A valid file may still require an
/// explicit local decision before it can print (e.g. unknown footprint at 90 °C).
pub fn review(path: &Path) -> Result<(Info, Result<bool, String>), String> {
    let (name, mut input, before) = source(path)?;
    let mut meta = metadata::Parser::default();
    let mut plate = Plate::default();
    loop {
        let block = read_block(&mut input)?;
        if block.is_empty() {
            break;
        }
        scan_rows(&block, &mut meta, |line, command, active| {
            if active {
                plate.command(command.trim());
            } else if let Some(comment) = line.trim_start().strip_prefix(';') {
                let text = comment.trim_start();
                if text.starts_with("printing object ") {
                    plate.object = true;
                } else if text.starts_with("stop printing object ") {
                    plate.object = false;
                }
            }
        })?;
    }
    let mut info = meta.finish(name)?;
    info.revision = revision(&before);
    info.identity = super::identity(&before);
    if info.revision != revision(&input.get_ref().metadata().map_err(error)?) {
        return Err("G-code changed while reading".into());
    }
    let zone = plate.zone(&info);
    Ok((info, zone))
}

/// Fast first-layer bed-zone detection for the local file preview. Stops as
/// soon as an object move leaves the centered 260 mm inner bed or layer 2
/// begins extruding.
pub fn detect_zone(path: &Path) -> Option<bool> {
    let (_, mut input, _) = source(path).ok()?;
    let mut plate = Plate::default();
    loop {
        let block = read_block(&mut input).ok()?;
        if block.is_empty() {
            break;
        }
        for raw in block.split(|&b| b == b'\n') {
            let Ok(line) = std::str::from_utf8(raw) else {
                continue;
            };
            let trimmed = line.trim();
            if let Some(comment) = trimmed.strip_prefix(';') {
                let text = comment.trim_start();
                if text.starts_with("printing object ") {
                    plate.object = true;
                } else if text.starts_with("stop printing object ") {
                    plate.object = false;
                }
            } else if !trimmed.is_empty() {
                let command = trimmed.split_once(';').map_or(trimmed, |(c, _)| c).trim();
                if !command.is_empty() {
                    plate.command(command);
                }
            }
            if plate.whole {
                return Some(true);
            }
            if plate.layer_done {
                return Some(false);
            }
        }
    }
    Some(match plate.bed_modes {
        1 => false,
        2 => true,
        _ => plate.whole || !plate.deposited,
    })
}

#[derive(Default)]
struct Plate {
    object: bool,
    deposited: bool,
    layer_done: bool,
    whole: bool,
    x: Option<f32>,
    y: Option<f32>,
    z: Option<f32>,
    first_z: Option<f32>,
    e: f32,
    relative_e: bool,
    bed_modes: u8,
    unknown_heat: bool,
}

// The Artisan's centered 260 mm square on a 400 mm plate, with 2 mm
// tolerance per side for insignificant slicer overhangs.
fn inside(x: f32, y: f32) -> bool {
    (68.0..=332.0).contains(&x) && (68.0..=332.0).contains(&y)
}

impl Plate {
    fn zone(&self, info: &Info) -> Result<bool, String> {
        let whole = self.whole || !self.deposited;
        let limit = if whole { 80 } else { 110 };
        if self.unknown_heat || self.bed_modes & !(1 << u8::from(whole)) != 0 {
            return Err(
                "G-code overrides the automatic bed zone or uses an unknown heat setting".into(),
            );
        }
        if info.bed.is_some_and(|t| t > limit) {
            let mode = if whole { "Whole bed" } else { "Inner bed" };
            return Err(format!(
                "{mode} cannot exceed {limit} °C. Check the sliced plate and bed temperature."
            ));
        }
        if info.nozzle.is_some_and(|t| t > 300) || info.tool.is_some_and(|id| id != 13) {
            return Err("Incompatible toolhead or nozzle temperature".into());
        }
        Ok(whole)
    }

    fn command(&mut self, command: &str) {
        let mut words = command.trim_start_matches('\u{feff}');
        if words.starts_with(['N', 'n']) {
            let _ = word(&mut words);
        }
        let Some((kind, code)) = word(&mut words) else {
            return;
        };
        match (kind, code) {
            (b'M', 140. | 190.) => {
                // In Marlin M140/M190 P0 and P1 override the panel's zone.
                while !words.is_empty() && !words.starts_with(['*', '(']) {
                    match word(&mut words) {
                        Some((b'P', mode @ (0. | 1.))) => self.bed_modes |= 1 << (mode as u8),
                        Some((b'S' | b'R', t)) if (0.0..=110.0).contains(&t) => {}
                        _ => {
                            self.unknown_heat = true;
                            break;
                        }
                    }
                }
            }
            (b'M', 141. | 191. | 149.) => self.unknown_heat = true,
            _ if self.whole || self.layer_done => {}
            (b'M', 82. | 83.) => self.relative_e = code == 83.,
            (b'G', 90.) => self.relative_e = false,
            (b'G', 28.) => {
                self.x = None;
                self.y = None;
                self.z = None;
            }
            (b'G', 18. | 19. | 20. | 91. | 5. | 53.0..=59.0) => self.whole = true,
            (b'G', 0. | 1. | 2. | 3. | 92.) => {
                let mut x = self.x;
                let mut y = self.y;
                let mut z = self.z;
                let (mut e, mut i, mut j) = (None, 0., 0.);
                let mut xy = false;
                while !words.is_empty() && !words.starts_with(['*', '(']) {
                    match word(&mut words) {
                        Some((b'X', v)) => {
                            x = Some(v);
                            xy = true;
                        }
                        Some((b'Y', v)) => {
                            y = Some(v);
                            xy = true;
                        }
                        Some((b'Z', v)) => z = Some(v),
                        Some((b'E', v)) => e = Some(v),
                        Some((b'I', v)) => i = v,
                        Some((b'J', v)) => j = v,
                        Some((b'F', _)) => {}
                        Some((_, _)) if e.is_none() && !words.contains(['E', 'e']) => {}
                        _ => {
                            self.whole = true;
                            return;
                        }
                    }
                }
                let reset = code == 92.;
                if reset && xy {
                    self.whole = true;
                    return;
                }
                let positive = if let Some(v) = e {
                    if self.relative_e && !reset {
                        self.e += v;
                        v > 0.
                    } else {
                        let old = self.e;
                        self.e = v;
                        v > old
                    }
                } else {
                    false
                };
                let arc = matches!(code, 2. | 3.);
                if self.object && positive && !reset && (xy || arc) {
                    if !self.deposited {
                        self.first_z = z;
                    } else if let (Some(fz), Some(cz)) = (self.first_z, z)
                        && cz > fz + 0.05
                    {
                        self.layer_done = true;
                        self.x = x;
                        self.y = y;
                        self.z = z;
                        return;
                    }
                    self.deposited = true;
                    self.whole = match (self.x, self.y, x, y) {
                        (Some(a), Some(b), Some(x), Some(y)) => {
                            !inside(a, b)
                                || !inside(x, y)
                                || (arc && !arc_inside((a, b), (x, y), (i, j), code == 2.))
                        }
                        _ => true,
                    };
                }
                self.x = x;
                self.y = y;
                self.z = z;
            }
            _ => {}
        }
    }
}

// Read compact as well as space-separated G-code words. A slicer E word
// following a coordinate is extrusion, never a floating-point exponent.
fn word(rest: &mut &str) -> Option<(u8, f32)> {
    let key = rest.as_bytes().first()?.to_ascii_uppercase();
    if !key.is_ascii_alphabetic() {
        return None;
    }
    let digits = rest[1..].trim_start();
    let n = digits
        .bytes()
        .take_while(|c| matches!(c, b'0'..=b'9' | b'.' | b'+' | b'-'))
        .count();
    let v = digits[..n].parse::<f32>().ok()?;
    *rest = digits[n..].trim_start();
    v.is_finite().then_some((key, v))
}

// Endpoints alone miss the bulge of an extruding arc. Check only cardinal
// extrema on the actual sweep rather than counting the entire enclosing circle.
fn arc_inside((a, b): (f32, f32), (x, y): (f32, f32), (i, j): (f32, f32), clockwise: bool) -> bool {
    use std::f32::consts::{FRAC_PI_2, TAU};
    let (cx, cy) = (a + i, b + j);
    let radius = i.hypot(j);
    if radius == 0. || ((x - cx).hypot(y - cy) - radius).abs() > 0.1 {
        return false;
    }
    let start = (-j).atan2(-i);
    let sweep = |angle: f32| {
        if clockwise {
            start - angle
        } else {
            angle - start
        }
        .rem_euclid(TAU)
    };
    let end = sweep((y - cy).atan2(x - cx));
    [(radius, 0.), (0., radius), (-radius, 0.), (0., -radius)]
        .into_iter()
        .enumerate()
        .all(|(k, (dx, dy))| {
            ((a, b) != (x, y) && sweep(k as f32 * FRAC_PI_2) > end) || inside(cx + dx, cy + dy)
        })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    #[test]
    fn only_deposition_inside_objects_selects_the_zone() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("plate.gcode");
        let check = |tail: &str| {
            fs::write(&file, format!("G90\nM83\nM140 S75\nG1 X5 Y10 E10\n; printing object a\nG1 X200 Y300\nG1 X69 E1\nG1 X10 E-.5\n; stop printing object a\n{tail}")).unwrap();
            review(&file).unwrap().1
        };
        assert_eq!(check("G1 X399 Y1 E100"), Ok(false));
        assert_eq!(
            check("; printing object b\nG0 X205 Y200\nG1 X67 E1"),
            Ok(true)
        );
        // Both endpoints are inside. Only the clockwise arc reaches Y340.
        let arc = "; printing object b\nG0 X150 Y290\n";
        assert_eq!(check(&format!("{arc}G2 X250 Y290 I50 J0 E1")), Ok(true));
        assert_eq!(check(&format!("{arc}G3 X250 Y290 I50 J0 E1")), Ok(false));
        assert!(check("M190 P1 R75").is_err());
        assert_eq!(check("M190 P0 R95"), Ok(false));
        assert!(check("G91\nM190 R95").is_err());

        // Upper-layer overhangs do not touch the bed and keep Inner bed.
        fs::write(
            &file,
            "G90\nM83\nM140 S75\n; printing object a\nG0 X200 Y200 Z0.2\nG1 X220 Y200 E1\nG0 Z0.4\nG1 X50 Y200 E1\n; stop printing object a\n",
        )
        .unwrap();
        assert_eq!(review(&file).unwrap().1, Ok(false));
        assert_eq!(detect_zone(&file), Some(false));

        fs::write(&file, "G1 X210 Y200 E1\nM190 S70").unwrap();
        assert_eq!(review(&file).unwrap().1, Ok(true));
        fs::write(
            &file,
            format!(
                "G28\n{}M03 S1\n{}",
                "; skip\n".repeat(22000),
                "; skip\n".repeat(22000)
            ),
        )
        .unwrap();
        assert!(review(&file).is_err());
    }
}
