#[cfg(any(feature = "machine", test))]
use md5::{Digest, Md5};
use std::fs::File;
use std::io::{self, BufRead, BufReader, Read, Seek, SeekFrom};
use std::path::{Component, Path, PathBuf};

mod metadata;
mod plate;
pub use plate::{detect_zone, review};

/// Serialize the panel’s check-and-rename operations with remote publication.
pub static LIBRARY_WRITE: std::sync::Mutex<()> = std::sync::Mutex::new(());

#[derive(Clone, Debug)]
pub struct Entry {
    pub name: String,
    pub path: PathBuf,
    pub folder: bool,
    pub size: u64,
    pub modified: Option<std::time::SystemTime>,
    pub children: Option<usize>,
}

pub type Identity = (u64, i64, i64);
pub fn identity(meta: &std::fs::Metadata) -> Option<Identity> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        Some((meta.ino(), meta.ctime(), meta.ctime_nsec()))
    }
    #[cfg(not(unix))]
    {
        let _ = meta;
        None
    }
}

#[derive(Clone, Debug, Default)]
pub struct Info {
    pub name: String,
    pub revision: (u64, Option<std::time::SystemTime>),
    pub identity: Option<Identity>,
    pub seconds: Option<u32>,
    pub grams: Option<f32>,
    pub filament_total: Option<f32>,
    pub object_height: Option<f32>,
    pub first_layer_height: Option<f32>,
    pub layer_height: Option<f32>,
    pub layers: Option<u32>,
    pub material: Option<String>,
    /// Snapmaker toolhead module ID.
    pub tool: Option<u8>,
    pub dual: bool,
    pub nozzle: Option<u16>,
    pub nozzle_right: Option<u16>,
    pub bed: Option<u16>,
    pub thumbnail: Option<Vec<u8>>,
}

pub(crate) fn fdm(path: &Path) -> bool {
    path.extension()
        .is_some_and(|ext| ext.eq_ignore_ascii_case("gcode") || ext.eq_ignore_ascii_case("gco"))
}

fn error(e: io::Error) -> String {
    e.to_string()
}

pub fn child_count(path: &Path) -> Option<usize> {
    Some(
        path.read_dir()
            .ok()?
            .flatten()
            .filter(|item| {
                !item.file_name().as_encoded_bytes().starts_with(b".")
                    && item
                        .file_type()
                        .is_ok_and(|kind| kind.is_dir() || (kind.is_file() && fdm(&item.path())))
            })
            .count(),
    )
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
            let meta = item.metadata().ok();
            items.push(Entry {
                name,
                path: item.path(),
                folder: kind.is_dir(),
                size: meta.as_ref().map_or(0, |m| m.len()),
                modified: meta.and_then(|m| m.modified().ok()),
                children: None,
            });
        }
    }
    items.sort_by_cached_key(|e| {
        let modified = if e.folder { None } else { e.modified };
        (
            e.folder,
            std::cmp::Reverse(modified),
            e.name.to_lowercase(),
            e.name.clone(),
        )
    });
    Ok(items)
}

const LIMIT: usize = 511;
#[cfg(any(feature = "machine", test))]
const STRIDE: u32 = 128;
const MAX_LINE: usize = 4 * 1024 * 1024;
const BLOCK: usize = 128 * 1024;

fn source(path: &Path) -> Result<(&str, BufReader<File>, std::fs::Metadata), String> {
    if !fdm(path) || !path.symlink_metadata().map_err(error)?.is_file() {
        return Err("Expected a .gcode or .gco file".into());
    }
    let name = path
        .file_name()
        .and_then(|n| n.to_str())
        .ok_or("Invalid filename")?;
    let file = File::open(path).map_err(error)?;
    let before = file.metadata().map_err(error)?;
    Ok((name, BufReader::with_capacity(65536, file), before))
}

fn revision(meta: &std::fs::Metadata) -> (u64, Option<std::time::SystemTime>) {
    (meta.len(), meta.modified().ok())
}

fn read_block(input: &mut BufReader<File>) -> Result<Vec<u8>, String> {
    // Finish the physical line so UTF-8, comments and CRLF never straddle blocks.
    let mut block = Vec::with_capacity(BLOCK + LIMIT);
    input
        .take(BLOCK as u64)
        .read_to_end(&mut block)
        .map_err(error)?;
    if !block.is_empty() && block.last() != Some(&b'\n') {
        input
            .take(MAX_LINE as u64)
            .read_until(b'\n', &mut block)
            .map_err(error)?;
    }
    Ok(block)
}

fn scan(
    block: &[u8],
    meta: &mut metadata::Parser,
    mut emit: impl FnMut(&str),
) -> Result<(), String> {
    scan_rows(block, meta, |_, command, active| {
        if active {
            emit(command);
        }
    })
}

fn scan_rows(
    block: &[u8],
    meta: &mut metadata::Parser,
    mut visit: impl FnMut(&str, &str, bool),
) -> Result<(), String> {
    if block.contains(&0) {
        return Err("NUL in G-code".into());
    }
    let text = std::str::from_utf8(block).map_err(|e| e.to_string())?;
    let mut start = 0;
    let mut comment = usize::MAX;
    for end in memchr::memchr2_iter(b';', b'\n', block).chain(std::iter::once(block.len())) {
        if block.get(end) == Some(&b';') {
            comment = comment.min(end);
            continue;
        }
        if start == block.len() {
            break;
        }
        let next = (end + 1).min(block.len());
        if next - start > MAX_LINE {
            return Err("Oversized G-code line".into());
        }
        let raw = &text[start..end];
        let line = raw.strip_suffix('\r').unwrap_or(raw);
        let command = if comment < end {
            &text[start..comment]
        } else {
            line
        };
        let active = meta.line(line, command)?;
        if active && command.len() + 1 >= LIMIT {
            return Err("G-code line exceeds controller capacity".into());
        }
        visit(line, command, active);
        start = next;
        comment = usize::MAX;
    }
    Ok(())
}

pub fn inspect(path: &Path) -> Result<Info, String> {
    let (name, mut input, before) = source(path)?;
    let mut meta = metadata::Parser::default();
    let mut read = 0;
    loop {
        let block = read_block(&mut input)?;
        if block.is_empty() {
            break;
        }
        scan(&block, &mut meta, |_| {})?;
        read += block.len() as u64;
        if meta.executable && read + (BLOCK as u64) < before.len() {
            // Orca stores estimates and filament usage at the end.
            input
                .seek(SeekFrom::Start(before.len() - BLOCK as u64))
                .map_err(error)?;
            input.skip_until(b'\n').map_err(error)?;
            read = before.len();
        }
    }
    if revision(&before) != revision(&input.get_ref().metadata().map_err(error)?) {
        return Err("G-code changed while reading".into());
    }
    let mut info = meta.finish(name)?;
    info.revision = revision(&before);
    info.identity = identity(&before);
    Ok(info)
}

#[cfg(any(feature = "machine", test))]
mod prepare;
#[cfg(any(feature = "machine", test))]
mod usage;

#[cfg(any(feature = "machine", test))]
pub struct Job {
    info: Info,
    md5: String,
    lines: u32,
    offsets: Vec<u64>,
    usage: usage::Index,
    reader: BufReader<File>,
    cursor: u32,
}

#[cfg(any(feature = "machine", test))]
impl Job {
    #[cfg(test)]
    pub fn open(path: &Path) -> Result<Self, String> {
        Self::open_in(
            path,
            &std::env::temp_dir(),
            &std::sync::atomic::AtomicBool::new(false),
        )
    }

    /// Use a writable app-private cache directory on Android.
    pub fn open_in(
        path: &Path,
        cache: &Path,
        cancelled: &std::sync::atomic::AtomicBool,
    ) -> Result<Self, String> {
        prepare::open(path, cache, cancelled)
    }

    #[cfg(feature = "machine")]
    pub fn info(&self) -> &Info {
        &self.info
    }
    pub fn usage(&self, consumed: u32) -> (Option<u32>, Option<f32>) {
        self.usage.at(consumed, self.lines)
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
        let mut out = Vec::with_capacity(11 + limit);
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
            // The controller requires a strictly smaller payload than its capacity.
            // Read one window, then put back only the unfinished line.
            let capacity = limit - 1;
            let read = self
                .reader
                .by_ref()
                .take(capacity as u64)
                .read_to_end(&mut out)
                .map_err(error)?;
            let used = memchr::memrchr(b'\n', &out[11..]).map_or(0, |i| i + 1);
            out.truncate(11 + used);
            next += memchr::memchr_iter(b'\n', &out[11..]).count() as u32;
            if read < capacity && (used != read || next != self.lines) {
                return Err("Incomplete job snapshot".into());
            }
            if used == 0 {
                return Err("Controller buffer too small for G-code line".into());
            }
            self.reader
                .seek_relative(used as i64 - read as i64)
                .map_err(error)?;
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
    fn original_identity_and_compact_stream_survive_source_changes() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("test.gco");
        fs::write(&file, b";abc\r\nG28 ;home\r\n\nG1 X1").unwrap();
        let mut job = Job::open(&file).unwrap();
        fs::write(&file, "G0").unwrap();
        assert_eq!(
            job.start_payload(),
            b"\x20\x0028d659e6f71056a62ac98cbd2c080f61\x08\x00test.gco\0"
        );
        assert_eq!(job.lines(), 2);
        assert_eq!(
            pull(&mut job, 0, 6).unwrap(),
            b"\0\0\0\0\0\0\0\0\0\x05\0G28 \n"
        );
        assert_eq!(&pull(&mut job, 1, 511).unwrap()[11..], b"G1 X1\n");
        assert_eq!(
            pull(&mut job, 2, 511).unwrap(),
            [201, 2, 0, 0, 0, 1, 0, 0, 0, 0, 0]
        );
        assert!(pull(&mut job, 0, 5).is_err());
        assert_eq!(&pull(&mut job, 0, 511).unwrap()[11..], b"G28 \nG1 X1\n");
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
            b"M03 S1".as_slice(),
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
        let source = format!(
            "{first}{second}{}G1 X8;last",
            "G1 X7\n  ; note\n\t\n".repeat(128)
        );
        fs::write(&file, &source).unwrap();
        let mut job = Job::open(&file).unwrap();
        assert_eq!(job.md5, format!("{:x}", Md5::digest(source.as_bytes())));
        assert_eq!(job.lines(), 129);
        assert_eq!(&pull(&mut job, 128, 511).unwrap()[11..], b"G1 X8\n");
        assert_eq!(&pull(&mut job, 0, 7).unwrap()[11..], b"G1 X7\n");
        fs::write(&file, format!("G28\n;{}", "a".repeat(MAX_LINE))).unwrap();
        assert!(Job::open(&file).is_err());
    }

    #[test]
    fn fast_preview_does_not_replace_validation() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("model.gcode");
        let moves = "G1 X1\n".repeat(120000);
        let source = format!(
            "M104 S205\nM109 T1 R215\nM140S60\n{moves}M3 S100\n{moves}M104 S0\n\
             ; filament used [g] = 2.5, 3\n; filament_type = PETG;TPU\n\
             ; estimated printing time (normal mode) = 15h 5m 59s\n; total layer number: 12\n\
             ; thumbnail begin 1x1 92\n; iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk\n; +A8AAQUBAScY42YAAAAASUVORK5CYII=\n; thumbnail end"
        );
        fs::write(&path, source).unwrap();
        let preview = inspect(&path).unwrap();
        assert_eq!(preview.material.as_deref(), Some("PETG / TPU"));
        assert_eq!(
            (preview.seconds, preview.grams, preview.layers),
            (Some(54359), Some(5.5), Some(12))
        );
        assert_eq!((preview.nozzle, preview.bed), (Some(215), Some(60)));
        assert!(preview.thumbnail.is_some());
        assert!(Job::open(&path).is_err());
        let source = format!(
            ";tool_head: dualExtruderToolheadForSM2\nM104 S230\n{moves};BED TEMPERATURE: 80\nM104 S180\n"
        );
        fs::write(&path, &source).unwrap();
        let job = Job::open(&path).unwrap();
        assert_eq!(
            (job.info.tool, job.info.nozzle, job.info.bed),
            (Some(13), Some(230), Some(80))
        );
        fs::write(
            &path,
            format!("{source};tool_head: singleExtruderToolheadForSM2"),
        )
        .unwrap();
        assert!(Job::open(&path).is_err());
    }

    #[cfg(unix)]
    #[test]
    fn library_orders_jobs_newest_first_and_excludes_unsafe_paths() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        fs::create_dir(root.join("folder")).unwrap();
        fs::write(root.join("A.GCO"), "G28").unwrap();
        File::open(root.join("A.GCO"))
            .unwrap()
            .set_modified(std::time::UNIX_EPOCH)
            .unwrap();
        fs::write(root.join("Z.gcode"), "G28").unwrap();
        fs::write(root.join("mill.cnc"), "G28").unwrap();
        std::os::unix::fs::symlink("..", root.join("escape")).unwrap();
        let items = entries(root, Path::new("")).unwrap();
        assert_eq!(
            items.iter().map(|e| e.name.as_str()).collect::<Vec<_>>(),
            ["Z.gcode", "A.GCO", "folder"]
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
                "Metadata {:?} mm filament, {:?} mm height, halfway {:?}, final {:?}",
                info.filament_total,
                info.object_height,
                job.usage(job.lines() / 2),
                job.usage(job.lines())
            );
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
