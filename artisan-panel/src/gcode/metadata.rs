use super::{Info, MAX_LINE};
use base64::{Engine, engine::general_purpose::STANDARD};

#[derive(Default)]
pub(super) struct Parser {
    info: Info,
    preparing: bool,
    tool_name: Option<String>,
    thumbnail: Option<String>,
    pub(super) executable: bool,
    usage: Vec<f32>,
    filament: Option<f32>,
}

impl Parser {
    #[cfg(any(feature = "machine", test))]
    pub(super) fn for_print() -> Self {
        Self {
            preparing: true,
            ..Self::default()
        }
    }

    #[cfg(any(feature = "machine", test))]
    pub(super) fn merge(&mut self, other: Self) -> Result<(), String> {
        self.executable |= other.executable;
        if let Some(name) = other.tool_name {
            if self.tool_name.as_ref().is_some_and(|old| old != &name) {
                return Err("Conflicting print toolhead".into());
            }
            self.tool_name = Some(name);
            self.info.tool = other.info.tool;
        }
        self.info.nozzle = self.info.nozzle.max(other.info.nozzle);
        self.info.nozzle_right = self.info.nozzle_right.max(other.info.nozzle_right);
        self.info.dual |= other.info.dual;
        self.info.layers = self.info.layers.max(other.info.layers);
        self.info.bed = self.info.bed.max(other.info.bed);
        Ok(())
    }

    /// Return whether this line belongs in the controller stream.
    pub(super) fn line(&mut self, line: &str, command: &str) -> Result<bool, String> {
        if matches!(command.as_bytes(), [b'G' | b'g', b'0'..=b'9', ..]) {
            self.thumbnail = None;
            self.executable = true;
            return Ok(true);
        }
        let command = command.trim();
        if !command.is_empty() {
            self.thumbnail = None;
            let command = command.trim_start_matches('\u{feff}');
            let command = command.strip_prefix(['N', 'n']).map_or(command, |s| {
                s.trim_start_matches(|c: char| c.is_ascii_digit())
                    .trim_start()
            });
            let bytes = command.as_bytes();
            if bytes.len() < 2 || !bytes[1].is_ascii_digit() {
                return Ok(true);
            }
            let code = bytes[0].to_ascii_uppercase();
            self.executable |= matches!(code, b'G' | b'M' | b'T');
            if code == b'M' {
                let digits = command[1..]
                    .split(|c: char| !c.is_ascii_digit())
                    .next()
                    .unwrap();
                match digits.parse::<u16>() {
                    Ok(3 | 4) => return Err("Spindle or laser command in print file".into()),
                    Ok(104 | 109) => {
                        target(&mut self.info.nozzle, command);
                        if command.contains("T1") || command.contains("t1") {
                            target(&mut self.info.nozzle_right, command);
                        }
                    }
                    Ok(140 | 190) => target(&mut self.info.bed, command),
                    _ => {}
                }
            }
            return Ok(true);
        }
        let Some(text) = line.trim_start().strip_prefix(';').map(str::trim) else {
            return Ok(false);
        };
        if !self.preparing && text.starts_with("thumbnail begin ") {
            self.thumbnail = Some(String::new());
        } else if text == "thumbnail end" {
            if let Some(data) = self.thumbnail.take() {
                self.png(&data);
            }
        } else if let Some(data) = &mut self.thumbnail {
            if data.len() + text.len() <= MAX_LINE {
                data.push_str(text);
            } else {
                self.thumbnail = None;
            }
        } else if let Some((key, value)) = text.split_once([':', '=']) {
            let value = value.trim();
            // Slicers emit thousands of short keys. Normalize them on the stack.
            let mut buf = [0; 80];
            let key = key.trim();
            let Some(normalized) = buf.get_mut(..key.len()) else {
                return Ok(false);
            };
            normalized.copy_from_slice(key.as_bytes());
            normalized.make_ascii_lowercase();
            match str::from_utf8(normalized).unwrap() {
                "header_type"
                    if !value.eq_ignore_ascii_case("3dp") && !value.eq_ignore_ascii_case("fdm") =>
                {
                    return Err("Not an FDM file".into());
                }
                "tool_head" => {
                    let lower = value.to_ascii_lowercase();
                    if value.is_empty()
                        || lower.contains("laser")
                        || lower.contains("cnc")
                        || self.tool_name.as_deref().is_some_and(|v| v != value)
                    {
                        return Err("Invalid or conflicting print toolhead".into());
                    }
                    self.tool_name = Some(value.to_owned());
                    self.info.tool = match value {
                        "dualExtruderToolheadForSM2" => Some(13),
                        "singleExtruderToolheadForSM2" => Some(0),
                        _ => None,
                    };
                }
                "extruder 0 print temperature" | "nozzle_temperature(°c)" => {
                    peak(&mut self.info.nozzle, value)
                }
                "extruder 1 print temperature" => {
                    peak(&mut self.info.nozzle, value);
                    peak(&mut self.info.nozzle_right, value);
                }
                "bed temperature" | "build_plate_temperature(°c)" => {
                    peak(&mut self.info.bed, value)
                }
                "layer_count" | "total layer number" | "total layers count" => {
                    self.info.layers = value.parse().ok()
                }
                _ if self.preparing => {}
                "max_z_height" | "maxz" | "object_height" => {
                    self.info.object_height = height(value)
                }
                "layer_height" => self.info.layer_height = height(value),
                "initial_layer_print_height" | "first_layer_height" => {
                    self.info.first_layer_height = height(value)
                }
                "filament used [mm]" | "total filament used [mm]" => {
                    self.info.filament_total = sum(value)
                }
                "filament used [m]" => self.info.filament_total = length_mm(value, 1000.),
                "filament used" if value.ends_with('m') => {
                    let scale = if value.ends_with("mm") { 1. } else { 1000. };
                    self.info.filament_total = length_mm(value, scale);
                }
                "time"
                | "estimated_time(s)"
                | "estimated print time"
                | "estimated printing time (normal mode)" => self.info.seconds = duration(value),
                "material_weight(g)" | "total filament used [g]" => self.info.grams = sum(value),
                "filament used [g]" => {
                    self.filament = sum(value);
                    if value.len() <= 256 && self.filament.is_some() {
                        self.usage = value
                            .split([',', ';'])
                            .filter_map(|s| s.trim().parse().ok())
                            .collect();
                    }
                }
                "extruder 0 material" | "filament_type" | "material"
                    if !value.is_empty() && value.len() <= 256 =>
                {
                    self.info.material = Some(value.to_owned())
                }
                "thumbnail" => self.png(
                    value
                        .strip_prefix("data:image/png;base64,")
                        .unwrap_or(value),
                ),
                _ => {}
            }
        }
        Ok(false)
    }

    fn png(&mut self, data: &str) {
        let Ok(bytes) = STANDARD.decode(data) else {
            return;
        };
        if bytes.starts_with(b"\x89PNG\r\n\x1a\n\0\0\0\rIHDR")
            && bytes.len() >= 24
            && bytes[16..24]
                .as_chunks::<4>()
                .0
                .iter()
                .all(|n| (1..=2048).contains(&u32::from_be_bytes(*n)))
            && self
                .info
                .thumbnail
                .as_ref()
                .is_none_or(|old| bytes.len() > old.len())
        {
            self.info.thumbnail = Some(bytes);
        }
    }

    pub(super) fn finish(mut self, name: &str) -> Result<Info, String> {
        if !self.executable {
            return Err("No executable print commands".into());
        }
        self.info.name = name.to_owned();
        if let Some(material) = &self.info.material {
            let names = material.split([';', ',']).map(str::trim);
            if names.clone().count() == self.usage.len() && self.usage.iter().any(|g| *g > 0.) {
                self.info.material = Some(
                    names
                        .zip(&self.usage)
                        .filter_map(|(name, &g)| (g > 0.).then_some(name))
                        .collect::<Vec<_>>()
                        .join(" / "),
                );
            }
        }
        self.info.grams = self.info.grams.or(self.filament);
        let used_extruders = self.usage.iter().filter(|&&g| g > 0.).count();
        self.info.dual = used_extruders > 1 || self.info.nozzle_right.is_some();
        Ok(self.info)
    }
}

fn peak(slot: &mut Option<u16>, value: &str) {
    if let Ok(n) = value.parse::<f32>()
        && n > 0.0
        && n <= u16::MAX as f32
    {
        *slot = (*slot).max(Some(n.round() as u16));
    }
}

fn target(slot: &mut Option<u16>, command: &str) {
    if let Some((_, rest)) = command.split_once(['S', 's', 'R', 'r']) {
        peak(
            slot,
            rest.trim_start()
                .split(|c: char| !c.is_ascii_digit() && c != '.')
                .next()
                .unwrap(),
        );
    }
}

fn height(value: &str) -> Option<f32> {
    value
        .parse::<f32>()
        .ok()
        .filter(|n| n.is_finite() && *n > 0.)
}

fn length_mm(value: &str, scale: f32) -> Option<f32> {
    value.split([',', ';']).try_fold(0f32, |total, part| {
        let length = part
            .trim()
            .trim_end_matches('m')
            .trim()
            .parse::<f32>()
            .ok()?;
        let mm = total + length * scale;
        (length >= 0. && mm.is_finite()).then_some(mm)
    })
}

fn sum(value: &str) -> Option<f32> {
    value.split([',', ';']).try_fold(0.0, |sum, s| {
        let n = s.trim().parse::<f32>().ok()?;
        (n >= 0.0 && (sum + n).is_finite()).then_some(sum + n)
    })
}

fn duration(value: &str) -> Option<u32> {
    if let Ok(n) = value.parse::<f64>() {
        return (0.0..=u32::MAX as f64).contains(&n).then_some(n as u32);
    }
    let mut total = 0u32;
    let mut rest = value;
    while !rest.is_empty() {
        let end = rest.find(|c: char| !c.is_ascii_digit())?;
        let amount = rest[..end].parse::<u32>().ok()?;
        let scale = match rest.as_bytes()[end] {
            b'd' => 86400,
            b'h' => 3600,
            b'm' => 60,
            b's' => 1,
            _ => return None,
        };
        total = total.checked_add(amount.checked_mul(scale)?)?;
        rest = rest[end + 1..].trim_start();
    }
    (!value.is_empty()).then_some(total)
}
