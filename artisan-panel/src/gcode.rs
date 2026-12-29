#[cfg(any(feature = "machine", test))]
use md5::{Digest, Md5};
use std::fs::File;
use std::io::{self, BufRead, BufReader, BufWriter, Read, Seek, SeekFrom, Write};
use std::path::{Component, Path, PathBuf};

mod metadata;

#[derive(Clone, Debug)]
pub struct Entry {
    pub name: String,
    pub path: PathBuf,
    pub folder: bool,
}

#[derive(Clone, Debug, Default)]
pub struct Info {
    pub name: String,
    pub revision: (u64, Option<std::time::SystemTime>),
    pub seconds: Option<u32>,
    pub grams: Option<f32>,
    pub layers: Option<u32>,
    pub material: Option<String>,
    /// Snapmaker toolhead module ID.
    pub tool: Option<u8>,
    pub nozzle: Option<u16>,
    pub bed: Option<u16>,
    pub thumbnail: Option<Vec<u8>>,
}

fn fdm(path: &Path) -> bool {
    path.extension()
        .is_some_and(|ext| ext.eq_ignore_ascii_case("gcode") || ext.eq_ignore_ascii_case("gco"))
}

fn error(e: io::Error) -> String {
    e.to_string()
}

pub fn entries(root: &Path, dir: &Path) -> Result<Vec<Entry>, String> {
    let mut path = root.canonicalize().map_err(error)?;
    for part in dir.components() {
        match part {
            Component::CurDir => continue,
            Component::Normal(name) => path.push(name),
            _ => return Err("Invalid library directory".into()),
        }
        if !path.symlink_metadata().map_err(error)?.is_dir() {
            return Err("Expected a library directory".into());
        }
    }
    let mut items = Vec::new();
    for item in path.read_dir().map_err(error)? {
        let item = item.map_err(error)?;
        let Ok(name) = item.file_name().into_string() else {
            continue;
        };
        let kind = item.file_type().map_err(error)?;
        if !name.starts_with('.') && (kind.is_dir() || (kind.is_file() && fdm(&item.path()))) {
            items.push(Entry {
                name,
                path: item.path(),
                folder: kind.is_dir(),
            });
        }
    }
    items.sort_by_cached_key(|e| (!e.folder, e.name.to_lowercase(), e.name.clone()));
    Ok(items)
}

const LIMIT: usize = 511;
const STRIDE: u32 = 128;
const MAX_LINE: usize = 4 * 1024 * 1024;
const BLOCK: usize = 128 * 1024;

pub fn inspect(path: &Path) -> Result<Info, String> {
    scan(path, None)
}

struct Snapshot {
    writer: BufWriter<File>,
    hash: std::sync::mpsc::SyncSender<Vec<u8>>,
    offsets: Vec<u64>,
    lines: u32,
}

fn scan(path: &Path, mut snapshot: Option<&mut Snapshot>) -> Result<Info, String> {
    if !fdm(path) || !path.symlink_metadata().map_err(error)?.is_file() {
        return Err("Expected a .gcode or .gco file".into());
    }
    let name = path
        .file_name()
        .and_then(|n| n.to_str())
        .ok_or("Invalid filename")?;
    if snapshot.is_some() && name.len() > 127 {
        return Err("Controller filename exceeds 127 bytes".into());
    }
    let file = File::open(path).map_err(error)?;
    let before = file.metadata().map_err(error)?;
    let mut input = BufReader::with_capacity(65536, file);
    let mut metadata = metadata::Parser::default();
    let mut offset = 0u64;
    let mut read = 0u64;
    loop {
        // Finish the last physical line so UTF-8 and CRLF never straddle blocks.
        let mut block = Vec::with_capacity(BLOCK + LIMIT);
        (&mut input)
            .take(BLOCK as u64)
            .read_to_end(&mut block)
            .map_err(error)?;
        if block.is_empty() {
            break;
        }
        if block.last() != Some(&b'\n') {
            (&mut input)
                .take(MAX_LINE as u64)
                .read_until(b'\n', &mut block)
                .map_err(error)?;
        }
        read += block.len() as u64;
        if block.contains(&0) {
            return Err("NUL in G-code".into());
        }
        let text = std::str::from_utf8(&block).map_err(|e| e.to_string())?;
        // Write consecutive unchanged lines as a single slice. The index
        // tracks output bytes, while cursor follows the original file.
        let mut unchanged = 0;
        let mut cursor = 0;
        for raw in text.split_inclusive('\n') {
            if raw.len() > MAX_LINE {
                return Err("Oversized G-code line".into());
            }
            let line = raw
                .strip_suffix("\r\n")
                .or_else(|| raw.strip_suffix('\n'))
                .unwrap_or(raw);
            let command = line.split_once(';').map_or(line, |(prefix, _)| prefix);
            // Keep the semicolon but omit the comment from the controller copy.
            let canonical_len = command.len() + usize::from(command.len() < line.len());
            if canonical_len + 1 >= LIMIT {
                return Err("G-code line exceeds controller capacity".into());
            }
            metadata.line(line, command)?;
            if let Some(s) = &mut snapshot {
                if s.lines.is_multiple_of(STRIDE) {
                    s.offsets.push(offset);
                }
                s.lines = s.lines.checked_add(1).ok_or("Too many G-code lines")?;
                if canonical_len + 1 != raw.len() || !raw.ends_with('\n') {
                    s.writer
                        .write_all(&block[unchanged..cursor + canonical_len])
                        .map_err(error)?;
                    s.writer.write_all(b"\n").map_err(error)?;
                    unchanged = cursor + raw.len();
                }
                cursor += raw.len();
                offset += canonical_len as u64 + 1;
            }
        }
        if let Some(s) = &mut snapshot {
            s.writer.write_all(&block[unchanged..]).map_err(error)?;
            s.hash
                .send(block)
                .map_err(|_| "G-code hash worker stopped")?;
        } else if metadata.executable && read + (BLOCK as u64) < before.len() {
            // Preview only. Orca stores estimates and filament usage at the end.
            input
                .seek(SeekFrom::Start(before.len() - BLOCK as u64))
                .map_err(error)?;
            input.skip_until(b'\n').map_err(error)?;
            read = before.len();
        }
    }
    let after = input.get_ref().metadata().map_err(error)?;
    if before.len() != after.len() || before.modified().ok() != after.modified().ok() {
        return Err("G-code changed while reading".into());
    }
    let mut info = metadata.finish(name)?;
    info.revision = (before.len(), before.modified().ok());
    Ok(info)
}

#[cfg(any(feature = "machine", test))]
pub struct Job {
    info: Info,
    md5: String,
    lines: u32,
    offsets: Vec<u64>,
    reader: BufReader<File>,
    cursor: u32,
}

#[cfg(any(feature = "machine", test))]
impl Job {
    #[cfg(any(test, not(target_os = "android")))]
    pub fn open(path: &Path) -> Result<Self, String> {
        Self::open_in(path, &std::env::temp_dir())
    }

    /// Use a writable app-private cache directory on Android.
    pub fn open_in(path: &Path, cache: &Path) -> Result<Self, String> {
        let file = tempfile::tempfile_in(cache).map_err(error)?;
        // Keep one block queued. Hash original bytes in order while the
        // reader validates and indexes the next block, including on USB.
        let (hash, blocks) = std::sync::mpsc::sync_channel::<Vec<u8>>(1);
        let worker = std::thread::Builder::new()
            .name("gcode-md5".into())
            .spawn(move || {
                let mut digest = Md5::new();
                for block in blocks {
                    digest.update(&block);
                }
                format!("{:x}", digest.finalize())
            })
            .map_err(error)?;
        let mut snapshot = Snapshot {
            writer: BufWriter::with_capacity(65536, file),
            hash,
            offsets: Vec::new(),
            lines: 0,
        };
        let info = scan(path, Some(&mut snapshot));
        drop(snapshot.hash);
        let md5 = worker.join().map_err(|_| "G-code hash worker failed")?;
        let info = info?;
        let mut file = snapshot.writer.into_inner().map_err(|e| e.to_string())?;
        file.rewind().map_err(error)?;
        Ok(Self {
            info,
            md5,
            lines: snapshot.lines,
            offsets: snapshot.offsets,
            reader: BufReader::new(file),
            cursor: 0,
        })
    }

    #[cfg(feature = "machine")]
    pub fn info(&self) -> &Info {
        &self.info
    }
    pub fn lines(&self) -> u32 {
        self.lines
    }

    pub fn start_payload(&self) -> Vec<u8> {
        let mut payload = Vec::new();
        for field in [&self.md5, &self.info.name] {
            payload.extend_from_slice(&(field.len() as u16).to_le_bytes());
            payload.extend_from_slice(field.as_bytes());
        }
        payload.push(0); // FDM
        payload
    }

    pub fn batch(&mut self, request: &[u8]) -> Result<Vec<u8>, String> {
        let [a, b, c, d, e, f] = *request else {
            return Err("Invalid AC:02 request".into());
        };
        let start = u32::from_le_bytes([a, b, c, d]);
        let limit = u16::from_le_bytes([e, f]) as usize;
        if start > self.lines || !(1..=LIMIT).contains(&limit) {
            return Err("Invalid G-code line or batch capacity".into());
        }
        let mut out = Vec::with_capacity(11 + limit + LIMIT);
        out.resize(11, 0);
        let mut next = start;
        if start == self.lines {
            out[0] = 201;
        } else {
            // Sequential pulls reuse the buffer. Retries and seeks scan at most one stride.
            if std::mem::replace(&mut self.cursor, u32::MAX) != start {
                let block = start / STRIDE;
                self.reader
                    .seek(SeekFrom::Start(self.offsets[block as usize]))
                    .map_err(error)?;
                for _ in block * STRIDE..start {
                    self.reader.skip_until(b'\n').map_err(error)?;
                }
            }
            while next < self.lines {
                let previous = out.len();
                self.reader.read_until(b'\n', &mut out).map_err(error)?;
                if previous == out.len() || out.last() != Some(&b'\n') {
                    return Err("Incomplete job snapshot".into());
                }
                if out.len() - 11 >= limit {
                    if next == start {
                        return Err("Controller buffer too small for G-code line".into());
                    }
                    self.reader
                        .seek_relative(previous as i64 - out.len() as i64)
                        .map_err(error)?;
                    out.truncate(previous);
                    break;
                }
                next += 1;
            }
            self.cursor = next;
        }
        out[1..5].copy_from_slice(&start.to_le_bytes());
        out[5..9].copy_from_slice(&next.wrapping_sub(1).to_le_bytes());
        let len = (out.len() - 11) as u16;
        out[9..11].copy_from_slice(&len.to_le_bytes());
        Ok(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    fn pull(job: &mut Job, line: u32, limit: u16) -> Result<Vec<u8>, String> {
        let mut req = line.to_le_bytes().to_vec();
        req.extend_from_slice(&limit.to_le_bytes());
        job.batch(&req)
    }

    #[test]
    fn original_identity_and_physical_lines_survive_source_changes() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("test.gco");
        fs::write(&file, b";abc\r\nG28 ;home\r\n\nG1 X1").unwrap();
        let mut job = Job::open(&file).unwrap();
        fs::write(&file, "G0").unwrap();
        assert_eq!(
            job.start_payload(),
            b"\x20\x0028d659e6f71056a62ac98cbd2c080f61\x08\x00test.gco\0"
        );
        assert_eq!(job.lines(), 4);
        assert_eq!(
            pull(&mut job, 0, 9).unwrap(),
            b"\0\0\0\0\0\x01\0\0\0\x08\0;\nG28 ;\n"
        );
        assert_eq!(&pull(&mut job, 2, 511).unwrap()[11..], b"\nG1 X1\n");
        assert_eq!(
            pull(&mut job, 4, 511).unwrap(),
            [201, 4, 0, 0, 0, 3, 0, 0, 0, 0, 0]
        );
        assert!(pull(&mut job, 1, 6).is_err());
        assert_eq!(&pull(&mut job, 1, 7).unwrap()[11..], b"G28 ;\n");
        assert!(pull(&mut job, 5, 511).is_err());
        assert!(pull(&mut job, 0, 512).is_err());
        assert!(job.batch(&[0; 5]).is_err());
    }

    #[test]
    fn sparse_seeks_and_strict_capacity() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("print.GCODE");
        let text: String = (0..1000).map(|i| format!("G1 X{i}\n")).collect();
        fs::write(&file, format!("{text}G1{}", " ".repeat(507))).unwrap();
        let mut job = Job::open(&file).unwrap();
        assert_eq!(pull(&mut job, 1000, 511).unwrap().len(), 521);
        for n in [511, 510, 512, 0, 999, 130] {
            let line = format!("G1 X{n}\n");
            assert_eq!(
                &pull(&mut job, n, line.len() as u16 + 1).unwrap()[11..],
                line.as_bytes()
            );
        }
        for invalid in [
            b"G1\n;\xff".as_slice(),
            b"G1\n;\0",
            b";header_type: cnc\nG1",
            b"M03 S1",
            b";empty",
            format!("G1{}", " ".repeat(508)).as_bytes(),
        ] {
            fs::write(&file, invalid).unwrap();
            assert!(Job::open(&file).is_err());
        }
    }

    #[test]
    fn block_edges_preserve_original_identity_and_normalized_offsets() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("edges.gcode");
        // First boundary splits a UTF-8 comment. Second splits CRLF.
        let first = format!(";{}é\n", "a".repeat(BLOCK - 2));
        let second = format!(";{}\r\n", "b".repeat(BLOCK - 2));
        let source = format!("{first}{second}{}G1 X8;last", "G1 X7\n".repeat(126));
        fs::write(&file, &source).unwrap();
        let mut job = Job::open(&file).unwrap();
        assert_eq!(job.md5, format!("{:x}", Md5::digest(source.as_bytes())));
        assert_eq!(job.lines(), 129);
        assert_eq!(&pull(&mut job, 128, 511).unwrap()[11..], b"G1 X8;\n");
        assert_eq!(&pull(&mut job, 0, 5).unwrap()[11..], b";\n;\n");
        fs::write(&file, format!("G28\n;{}", "a".repeat(MAX_LINE))).unwrap();
        assert!(Job::open(&file).is_err());
    }

    #[test]
    fn fast_preview_does_not_replace_validation() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("model.gcode");
        let moves = "G1 X1\n".repeat(24000);
        fs::write(&path,format!("M104 S230\n{moves}M3 S100\n{moves}; filament used [g] = 365.18, 0.00\n; filament_type = PETG;TPU\n; estimated printing time (normal mode) = 15h 5m 59s\n")).unwrap();
        let preview = inspect(&path).unwrap();
        assert_eq!(preview.material.as_deref(), Some("PETG"));
        assert_eq!(preview.seconds, Some(54359));
        assert!(Job::open(&path).is_err());
    }

    #[test]
    fn slicer_footer_and_peak_temperatures() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("print.gcode");
        fs::write(&file,";header_type: 3dp\n;tool_head: dualExtruderToolheadForSM2\nM104 S205\nM109 T1 R215\nM140S60\nM104 S0\n; filament used [g] = 2.5, 3\n; estimated printing time (normal mode) = 1h 2m 3s\n; total layer number: 12\n; thumbnail begin 1x1 92\n; iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk\n; +A8AAQUBAScY42YAAAAASUVORK5CYII=\n; thumbnail end").unwrap();
        let info = inspect(&file).unwrap();
        assert_eq!(
            (info.seconds, info.grams, info.layers),
            (Some(3723), Some(5.5), Some(12))
        );
        assert_eq!(
            (info.tool, info.nozzle, info.bed),
            (Some(13), Some(215), Some(60))
        );
        assert!(info.thumbnail.is_some());
    }

    #[cfg(unix)]
    #[test]
    fn library_excludes_links_and_parent_traversal() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        fs::create_dir(root.join("folder")).unwrap();
        fs::write(root.join("A.GCO"), "G28").unwrap();
        fs::write(root.join("mill.cnc"), "G28").unwrap();
        std::os::unix::fs::symlink("..", root.join("escape")).unwrap();
        let items = entries(root, Path::new("")).unwrap();
        assert_eq!(
            items.iter().map(|e| e.name.as_str()).collect::<Vec<_>>(),
            ["folder", "A.GCO"]
        );
        for path in ["..", "escape", "/"] {
            assert!(entries(root, Path::new(path)).is_err());
        }
    }
}

#[test]
#[ignore = "set ARTISAN_GCODE to a local print file"]
fn benchmark_file() {
    use std::time::Instant;
    let path = PathBuf::from(std::env::var_os("ARTISAN_GCODE").expect("ARTISAN_GCODE"));
    let mut runs = [Vec::new(), Vec::new(), Vec::new(), Vec::new()];
    for n in 0..11 {
        let start = Instant::now();
        let info = inspect(&path).unwrap();
        let inspected = Instant::now();
        let image = info
            .thumbnail
            .as_ref()
            .map(|png| rune_codecs::png::decode_rgba8(png, Default::default()).unwrap());
        let decoded = Instant::now();
        let mut job = Job::open(&path).unwrap();
        let indexed = Instant::now();
        let mut next = 0u32;
        let mut batches = 0;
        while next < job.lines() {
            let mut request = [0; 6];
            request[..4].copy_from_slice(&next.to_le_bytes());
            request[4..].copy_from_slice(&511u16.to_le_bytes());
            let data = job.batch(&request).unwrap();
            let end = u32::from_le_bytes(data[5..9].try_into().unwrap());
            assert!(end >= next);
            next = end + 1;
            batches += 1;
        }
        let streamed = Instant::now();
        assert_eq!(next, job.lines());
        if n == 0 {
            println!(
                "{} bytes, {} lines, {batches} batches, PNG {:?}, {:?} s, {:?} layers, {:?} g, {:?}, {:?}/{:?} °C",
                path.metadata().unwrap().len(),
                job.lines(),
                image.map(|i| (i.info.width, i.info.height)),
                info.seconds,
                info.layers,
                info.grams,
                info.material,
                info.nozzle,
                info.bed
            );
        }
        for (r, dt) in runs.iter_mut().zip([
            inspected - start,
            decoded - inspected,
            indexed - decoded,
            streamed - indexed,
        ]) {
            r.push(dt.as_secs_f64() * 1000.)
        }
    }
    for (name, mut v) in ["inspect", "decode", "snapshot", "batch"]
        .into_iter()
        .zip(runs)
    {
        v.sort_by(f64::total_cmp);
        println!(
            "{name} median {:.2} ms (range {:.2} to {:.2})",
            v[5], v[0], v[10]
        );
    }
}
