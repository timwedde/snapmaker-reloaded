//! History outlives network sessions. The controller publishes to the in-memory
//! recorder even when Android has suspended the surface. Only the storage worker
//! writes snapshots, never the controller thread or the UI.
use crate::{
    gcode,
    machine::{Phase, Status},
};
use serde::{Deserialize, Serialize};
use std::{
    fs, io,
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
    time::{Instant, SystemTime, UNIX_EPOCH},
};

#[derive(Clone, Copy, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Outcome {
    InProgress,
    Completed,
    Cancelled,
    Error,
    Interrupted,
}

#[derive(Clone, Serialize, Deserialize)]
struct Estimates {
    estimated_time: Option<u32>,
    filament_weight_total: Option<f32>,
    filament_type: Option<String>,
}

#[derive(Clone, Serialize, Deserialize)]
pub struct Job {
    job_id: String,
    pub filename: String,
    pub usb: bool,
    pub status: Outcome,
    start_time: f64,
    end_time: Option<f64>,
    print_duration: u32,
    total_duration: u32,
    metadata: Estimates,
}

#[derive(Clone, Serialize, Deserialize)]
pub struct Record {
    pub job: Job,
    revision: (u64, Option<SystemTime>),
    identity: Option<gcode::Identity>,
}

impl Record {
    pub fn matches(
        &self,
        revision: (u64, Option<SystemTime>),
        identity: Option<gcode::Identity>,
    ) -> bool {
        !self.job.usb
            && self.job.status != Outcome::InProgress
            && self.revision.1.is_some()
            && self.revision == revision
            && self.identity == identity
    }
}

#[derive(Default)]
struct Activity {
    pending: Option<Record>,
    latest: Option<Record>,
    started: Option<Instant>,
    checkpoint: u32,
}

struct Store {
    dir: Option<PathBuf>,
    live: Mutex<Activity>,
    // Lazily index filenames once, then read just the page requested.
    ids: Mutex<Option<Vec<String>>>,
}

#[derive(Clone)]
pub struct History(Arc<Store>);

impl Default for History {
    fn default() -> Self {
        let extension = if cfg!(feature = "machine") {
            "history"
        } else {
            "sim-history"
        };
        Self::new((!cfg!(test)).then(|| crate::settings::path().with_extension(extension)))
    }
}

fn now() -> f64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs_f64()
}

impl History {
    pub fn new(dir: Option<PathBuf>) -> Self {
        Self(Arc::new(Store {
            dir,
            live: Mutex::default(),
            ids: Mutex::default(),
        }))
    }

    pub fn prepare(&self, dir: &Path, usb: bool, info: &gcode::Info) {
        let filename = dir.join(&info.name).to_string_lossy().into_owned();
        self.0.live.lock().unwrap().pending = Some(Record {
            job: Job {
                job_id: String::new(),
                filename,
                usb,
                status: Outcome::InProgress,
                start_time: 0.,
                end_time: None,
                print_duration: 0,
                total_duration: 0,
                metadata: Estimates {
                    estimated_time: info.seconds,
                    filament_weight_total: info.grams,
                    filament_type: info.material.clone(),
                },
            },
            revision: info.revision,
            identity: info.identity,
        });
    }

    /// A rejected preflight never entered the print lifecycle. Wait until the
    /// controller actually starts the job before assigning an ID.
    pub fn observe(&self, status: &Status) -> Option<Record> {
        use Phase::*;
        let mut live = self.0.live.lock().unwrap();
        let mut save = false;
        if matches!(status.phase, Starting | Heating | Printing)
            && let Some(mut record) = live.pending.take()
        {
            let time = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap_or_default();
            record.job.job_id = format!(
                "{:016x}{:016x}",
                time.as_micros(),
                getrandom::u64().unwrap_or(time.subsec_nanos().into())
            );
            record.job.start_time = time.as_secs_f64();
            live.latest = Some(record);
            live.started = Some(Instant::now());
            live.checkpoint = 0;
            save = true;
        }
        let total = live.started?.elapsed().as_secs() as u32;
        let outcome = match status.phase {
            Complete => Some(Outcome::Completed),
            Stopped => Some(Outcome::Cancelled),
            Failed => Some(Outcome::Error),
            Idle | Standby | Unconfirmed => Some(Outcome::Interrupted),
            _ if !status.connected => Some(Outcome::Interrupted),
            _ => None,
        };
        if outcome.is_some() {
            live.started = None;
            save = true;
        } else if total.saturating_sub(live.checkpoint) >= 60 {
            live.checkpoint = total;
            save = true;
        }
        let record = live.latest.as_mut()?;
        record.job.print_duration = status.elapsed;
        record.job.total_duration = total.max(status.elapsed);
        if let Some(outcome) = outcome {
            record.job.status = outcome;
            record.job.end_time = Some(now());
        }
        save.then(|| record.clone())
    }

    pub fn save(&self, record: &Record) -> io::Result<()> {
        let Some(dir) = &self.0.dir else {
            return Ok(());
        };
        fs::create_dir_all(dir)?;
        let file = tempfile::NamedTempFile::new_in(dir)?;
        serde_json::to_writer(file.as_file(), record)?;
        file.as_file().sync_all()?;
        let id = &record.job.job_id;
        file.persist(dir.join(format!("{id}.json")))?;
        fs::File::open(dir)?.sync_all()?;
        if let Some(ids) = self.0.ids.lock().unwrap().as_mut()
            && let Err(i) = ids.binary_search(id)
        {
            ids.insert(i, id.clone());
        }
        Ok(())
    }

    pub fn get(&self, id: &str) -> io::Result<Record> {
        if let Some(record) = self
            .0
            .live
            .lock()
            .unwrap()
            .latest
            .as_ref()
            .filter(|r| r.job.job_id == id)
        {
            return Ok(record.clone());
        }
        if !valid_id(id) {
            return Err(io::ErrorKind::NotFound.into());
        }
        let dir = self.0.dir.as_ref().ok_or(io::ErrorKind::NotFound)?;
        let mut record: Record =
            serde_json::from_slice(&fs::read(dir.join(format!("{id}.json")))?)?;
        // An unfinished checkpoint belonging to a previous process has no
        // trustworthy end timestamp or outcome.
        if record.job.status == Outcome::InProgress {
            record.job.status = Outcome::Interrupted;
        }
        Ok(record)
    }

    pub fn page(&self, start: usize, limit: usize) -> io::Result<(usize, Vec<Record>)> {
        let mut index = self.0.ids.lock().unwrap();
        if index.is_none() {
            let mut ids = Vec::new();
            if let Some(dir) = &self.0.dir
                && dir.try_exists()?
            {
                for file in fs::read_dir(dir)? {
                    let name = file?.file_name();
                    if let Some(id) = name
                        .to_str()
                        .and_then(|s| s.strip_suffix(".json"))
                        .filter(|s| valid_id(s))
                    {
                        ids.push(id.to_owned());
                    }
                }
            }
            ids.sort_unstable();
            *index = Some(ids);
        }
        let ids = index.as_ref().unwrap();
        let latest = self
            .0
            .live
            .lock()
            .unwrap()
            .latest
            .as_ref()
            .map(|r| r.job.job_id.clone())
            .filter(|id| ids.binary_search(id).is_err());
        let count = ids.len() + usize::from(latest.is_some());
        let page: Vec<_> = latest
            .iter()
            .chain(ids.iter().rev())
            .skip(start)
            .take(limit)
            .cloned()
            .collect();
        drop(index);
        let mut records = Vec::with_capacity(page.len());
        for id in page {
            match self.get(&id) {
                Ok(record) => records.push(record),
                Err(e) if e.kind() == io::ErrorKind::InvalidData => continue,
                Err(e) => return Err(e),
            }
        }
        Ok((count, records))
    }
}

fn valid_id(id: &str) -> bool {
    id.len() == 32 && id.bytes().all(|b| b.is_ascii_hexdigit())
}

#[test]
fn incomplete_jobs_recover_without_claiming_success_and_pages_keep_older_outcomes() {
    let dir = tempfile::tempdir().unwrap();
    let open = || History::new(Some(dir.path().to_owned()));
    let history = open();
    let info = gcode::Info {
        name: "test.gcode".into(),
        seconds: Some(3600),
        grams: Some(30.),
        ..Default::default()
    };
    let mut status = Status {
        connected: true,
        phase: Phase::Starting,
        ..Default::default()
    };
    history.prepare(Path::new("models"), false, &info);
    history.save(&history.observe(&status).unwrap()).unwrap();
    status.phase = Phase::Printing;
    status.elapsed = 75;
    history.0.live.lock().unwrap().started =
        Some(Instant::now() - std::time::Duration::from_secs(90));
    history.save(&history.observe(&status).unwrap()).unwrap();
    let restarted = open();
    let (_, jobs) = restarted.page(0, 1).unwrap();
    assert!(jobs[0].job.status == Outcome::Interrupted);
    assert_eq!(jobs[0].job.print_duration, 75);
    assert!(jobs[0].job.end_time.is_none());
    for (phase, outcome) in [
        (Phase::Stopped, Outcome::Cancelled),
        (Phase::Failed, Outcome::Error),
        (Phase::Complete, Outcome::Completed),
    ] {
        restarted.prepare(Path::new(""), true, &info);
        status.phase = Phase::Heating;
        restarted
            .save(&restarted.observe(&status).unwrap())
            .unwrap();
        status.phase = phase;
        restarted
            .save(&restarted.observe(&status).unwrap())
            .unwrap();
        assert!(restarted.observe(&status).is_none());
        let latest = restarted.page(0, 1).unwrap().1;
        assert!(latest[0].job.status == outcome && latest[0].job.end_time.is_some());
        assert!(!latest[0].matches(info.revision, info.identity));
    }
    let (count, older) = open().page(1, 2).unwrap();
    assert_eq!((count, older.len()), (4, 2));
    assert!(older[0].job.status == Outcome::Error && older[1].job.status == Outcome::Cancelled);
}
