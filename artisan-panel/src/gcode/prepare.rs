use super::*;
use std::io::Write;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::sync_channel;
use std::thread;

struct Block {
    bytes: Vec<u8>,
    commands: Vec<(u16, usage::Event)>,
    layers: Vec<(u32, u32)>,
    meta: metadata::Parser,
}

fn validate(raw: &[u8]) -> Result<Block, String> {
    let mut bytes = Vec::with_capacity(raw.len().min(BLOCK));
    let mut layers = Vec::new();
    let mut commands = Vec::with_capacity(raw.len().min(BLOCK) / 24);
    let mut meta = metadata::Parser::for_print();
    scan_rows(raw, &mut meta, |line, command, active| {
        if !active {
            if let Some(layer) = usage::layer(line) {
                layers.push((commands.len() as u32, layer));
            }
            return;
        }
        bytes.extend_from_slice(command.as_bytes());
        bytes.push(b'\n');
        commands.push(((command.len() + 1) as u16, usage::command(command)));
    })?;
    Ok(Block {
        bytes,
        commands,
        layers,
        meta,
    })
}

pub(super) fn open(path: &Path, cache: &Path, cancelled: &AtomicBool) -> Result<Job, String> {
    let (name, mut input, before) = source(path)?;
    if name.len() > 127 {
        return Err("Controller filename exceeds 127 bytes".into());
    }
    let initial = revision(&before);
    let mut file = tempfile::tempfile_in(cache).map_err(error)?;
    let mut usage = usage::Index::default();
    let mut offsets = Vec::new();
    let mut lines = 0u32;
    let mut offset = 0u64;
    let mut meta = metadata::Parser::for_print();

    // Two validators share the scan. Reading/hashing and writing stay ordered
    // and overlap validation. Bounded queues limit memory even on slow storage.
    let md5 = thread::scope(|scope| -> Result<_, String> {
        let mut inputs = Vec::new();
        let mut outputs = Vec::new();
        for _ in 0..2 {
            let (send, work) = sync_channel::<Vec<u8>>(1);
            let (done, receive) = sync_channel(1);
            inputs.push(send);
            outputs.push(receive);
            thread::Builder::new()
                .spawn_scoped(scope, move || {
                    for raw in work {
                        if done.send(validate(&raw)).is_err() {
                            break;
                        }
                    }
                })
                .map_err(error)?;
        }
        let reader = thread::Builder::new()
            .spawn_scoped(scope, move || {
                let mut digest = Md5::new();
                for send in inputs.iter().cycle() {
                    if cancelled.load(Ordering::Relaxed) {
                        return Err("Print preparation cancelled".into());
                    }
                    let block = read_block(&mut input)?;
                    if block.is_empty() {
                        break;
                    }
                    digest.update(&block);
                    send.send(block).map_err(|_| "G-code validator stopped")?;
                }
                if initial != revision(&input.get_ref().metadata().map_err(error)?) {
                    return Err("G-code changed while reading".to_string());
                }
                Ok(format!("{:x}", digest.finalize()))
            })
            .map_err(error)?;
        for receive in outputs.iter().cycle() {
            let Ok(block) = receive.recv() else {
                break;
            };
            if cancelled.load(Ordering::Relaxed) {
                return Err("Print preparation cancelled".into());
            }
            let block = block?;
            meta.merge(block.meta)?;
            for (position, layer) in block.layers {
                usage.marker(lines.saturating_add(position), layer);
            }
            for (len, event) in block.commands {
                usage.observe(lines, event);
                if lines.is_multiple_of(STRIDE) {
                    offsets.push(offset);
                }
                lines = lines.checked_add(1).ok_or("Too many G-code lines")?;
                offset += u64::from(len);
            }
            file.write_all(&block.bytes).map_err(error)?;
        }
        reader.join().map_err(|_| "G-code reader failed")?
    })?;
    let mut info = meta.finish(name)?;
    info.revision = initial;
    info.layers = info.layers.or_else(|| usage.total_layers());
    file.rewind().map_err(error)?;
    Ok(Job {
        info,
        md5,
        lines,
        offsets,
        usage,
        reader: BufReader::with_capacity(65536, file),
        cursor: 0,
    })
}
