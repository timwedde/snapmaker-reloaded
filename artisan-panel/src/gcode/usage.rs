//! Markers refer to the compact executable stream sent to the controller.
//! Workers parse individual commands, the ordered writer carries modal state
//! across blocks. Retain one cumulative length per seek stride, not per move.
use super::STRIDE;

pub(super) enum Event {
    Move(f32),
    Reset(f32),
    Relative(bool),
    Tool(usize),
    None,
}

pub(super) fn command(line: &str) -> Event {
    let line = line.trim_start();
    let line = if line.starts_with(['N', 'n']) {
        line[1..]
            .trim_start_matches(|c: char| c.is_ascii_digit())
            .trim_start()
    } else {
        line
    };
    let bytes = line.as_bytes();
    if bytes.len() < 2 {
        return Event::None;
    }
    let kind = bytes[0].to_ascii_uppercase();
    if !matches!(kind, b'G' | b'T' | b'M') {
        return Event::None;
    }
    let n = bytes[1..].iter().take_while(|c| c.is_ascii_digit()).count();
    // G90.1 etc. change arc mode, not extrusion positioning.
    if bytes.get(n + 1) == Some(&b'.') {
        return Event::None;
    }
    let Ok(code) = line[1..n + 1].parse::<u8>() else {
        return Event::None;
    };
    match (kind, code) {
        (b'M', 82 | 83) => Event::Relative(code == 83),
        (b'G', 90 | 91) => Event::Relative(code == 91),
        (b'T', 0 | 1) => Event::Tool(code as usize),
        (b'G', 0..=3 | 92) => {
            let Some(i) = memchr::memchr2(b'E', b'e', bytes) else {
                return Event::None;
            };
            let value = line[i + 1..].trim_start();
            let end = value
                .bytes()
                .position(|c| !matches!(c, b'0'..=b'9' | b'.' | b'-' | b'+'))
                .unwrap_or(value.len());
            let Ok(v) = value[..end].parse::<f32>() else {
                return Event::None;
            };
            if !v.is_finite() {
                return Event::None;
            }
            if code == 92 {
                Event::Reset(v)
            } else {
                Event::Move(v)
            }
        }
        _ => Event::None,
    }
}

pub(super) fn layer(line: &str) -> Option<u32> {
    let s = line.trim_start().strip_prefix(';')?.trim_start();
    if s.eq_ignore_ascii_case("LAYER_CHANGE") || s.eq_ignore_ascii_case("CHANGE_LAYER") {
        return Some(0);
    }
    let (key, value) = s.split_once(':')?;
    if key.eq_ignore_ascii_case("layer_num") || key.eq_ignore_ascii_case("layer") {
        return value.trim().parse::<u32>().ok()?.checked_add(1);
    }
    None
}

#[derive(Default)]
pub(super) struct Index {
    layers: Vec<(u32, u32)>,
    lengths: Vec<f32>,
    initial: Vec<f32>,
    total: f64,
    position: f64,
    relative: bool,
    tool: usize,
    debt: [f64; 2],
}

impl Index {
    pub fn total_layers(&self) -> Option<u32> {
        self.layers.last().map(|&(_, layer)| layer)
    }

    pub fn marker(&mut self, line: u32, number: u32) {
        let (last, prior) = self.layers.last().copied().unwrap_or_default();
        if self.layers.len() >= 65536 {
            return;
        }
        let layer = if number == 0 { prior + 1 } else { number };
        if layer <= 65536 && (self.layers.is_empty() || (last != line && layer > prior)) {
            self.layers.push((line, layer));
        }
    }

    pub fn observe(&mut self, line: u32, event: Event) {
        // Preserve the short startup/purge sequence exactly so a later purge
        // does not imply filament consumption during homing or heating.
        if line < STRIDE {
            self.initial.push(self.total as f32);
        }
        if line.is_multiple_of(STRIDE) {
            self.lengths.push(self.total as f32);
        }
        match event {
            Event::Reset(e) => self.position = e.into(),
            Event::Relative(relative) => self.relative = relative,
            Event::Tool(tool) => self.tool = tool,
            Event::Move(e) => {
                let delta = if self.relative {
                    e as f64
                } else {
                    e as f64 - self.position
                };
                self.position += delta;
                let debt = &mut self.debt[self.tool];
                self.total += (delta - *debt).max(0.);
                *debt = (*debt - delta).max(0.);
            }
            Event::None => {}
        }
    }

    pub fn at(&self, line: u32, lines: u32) -> (Option<u32>, Option<f32>) {
        let n = self.layers.partition_point(|(start, _)| *start < line);
        let layer = n.checked_sub(1).map(|i| self.layers[i].1);
        let used = if self.total <= 0. || self.total > f32::MAX as f64 {
            None
        } else if let Some(used) = self.initial.get(line as usize) {
            Some(*used)
        } else if line >= lines {
            Some(self.total as f32)
        } else {
            let i = (line / STRIDE) as usize;
            let Some(&a) = self.lengths.get(i) else {
                return (layer, None);
            };
            let b = self
                .lengths
                .get(i + 1)
                .copied()
                .unwrap_or(self.total as f32);
            Some(
                a + (b - a)
                    * ((line % STRIDE) as f32 / (lines - i as u32 * STRIDE).min(STRIDE) as f32),
            )
        };
        (layer, used)
    }
}

#[test]
fn markers_and_extrusion_follow_compact_commands_across_block_boundaries() {
    use super::{BLOCK, Job, inspect};
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("extrusion.gcode");
    let mut source = String::from(
        "π\n; total layer number: 2\n; max_z_height: 0.4\n;LAYER_CHANGE\n; layer_num: 0\nM83\ng1x3e5\nG1 E-2\n",
    );
    source.push_str(&format!(";{}\n", " ".repeat(BLOCK)));
    source.push_str("G90.1\nG1 E2\n;LAYER_CHANGE\n; layer_num: 1\nG3 X12 E3\nM82\nG92 E100\nG1 E104\n; filament used [mm] = 8, 4\n");
    std::fs::write(&path, source).unwrap();
    let info = inspect(&path).unwrap();
    assert_eq!(info.filament_total, Some(12.));
    assert_eq!(info.object_height, Some(0.4));
    let job = Job::open(&path).unwrap();
    assert_eq!(job.usage(1), (None, Some(0.)));
    assert_eq!(job.usage(6), (Some(1), Some(5.)));
    assert_eq!(job.usage(7), (Some(2), Some(8.)));
    assert_eq!(job.usage(job.lines()), (Some(2), Some(12.)));
    std::fs::write(&path, "; filament used [m] = 1.2, 0.3\nG1 X1\n").unwrap();
    assert_eq!(inspect(&path).unwrap().filament_total, Some(1500.));
}
