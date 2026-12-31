use crate::machine::JOG_SPEEDS;
use std::{
    fs,
    io::Write,
    path::{Path, PathBuf},
};

pub const IDLE_MINUTES: [u64; 5] = [0, 5, 15, 30, 60];
pub const STANDBY_DELAYS: [u64; 5] = [15, 30, 60, 120, 300];

#[derive(Clone, PartialEq, Eq)]
pub struct Saved {
    pub dark: bool,
    pub machine_name: String,
    pub grid: usize,
    pub bed_temp: u16,
    pub jog_speed: [u16; 2],
    pub idle_minutes: u64,
    pub standby_default: bool,
    pub standby_delay: u64,
    pub brightness: u8,
    pub remote_enabled: bool,
    pub remote_key: String,
}

impl Default for Saved {
    fn default() -> Self {
        Self {
            dark: false,
            machine_name: "Artisan A400".into(),
            grid: 5,
            bed_temp: 70,
            jog_speed: [120, 40],
            brightness: 100,
            remote_enabled: false,
            remote_key: String::new(),
            idle_minutes: 0,
            standby_default: false,
            standby_delay: 30,
        }
    }
}

pub fn path() -> PathBuf {
    if cfg!(target_os = "android") {
        return PathBuf::from(if cfg!(feature = "machine") {
            "/data/user_de/0/dev.snapmaker.artisanpanel.machine/files/settings.conf"
        } else {
            "/data/user_de/0/dev.snapmaker.artisanpanel/files/settings.conf"
        });
    }
    if let Some(p) = std::env::var_os("ARTISAN_SETTINGS") {
        return PathBuf::from(p);
    }
    if let Some(xdg) = std::env::var_os("XDG_CONFIG_HOME") {
        return PathBuf::from(xdg).join("artisan-panel/settings.conf");
    }
    if let Some(home) = std::env::var_os("HOME") {
        return PathBuf::from(home).join(".config/artisan-panel/settings.conf");
    }
    PathBuf::from(".artisan-panel.conf")
}

pub fn load() -> Saved {
    load_from(&path())
}

pub fn save(saved: &Saved) -> std::io::Result<()> {
    save_to(&path(), saved)
}

/// Four independent short words and a three-digit suffix give 51.3 bits.
pub fn new_remote_key() -> Result<String, getrandom::Error> {
    fn draw(limit: u32) -> Result<usize, getrandom::Error> {
        // Reject the incomplete final range to keep every choice equiprobable.
        loop {
            let value = getrandom::u32()?;
            if value < u32::MAX - u32::MAX % limit {
                return Ok((value % limit) as usize);
            }
        }
    }

    let words: Vec<_> = include_str!("../assets/eff-short-words.txt")
        .lines()
        .collect();
    let mut parts = [""; 4];
    for part in &mut parts {
        *part = words[draw(words.len() as u32)?];
    }
    Ok(format!("{}-{:03}", parts.join("-"), draw(1000)?))
}

pub fn load_from(path: &Path) -> Saved {
    let mut out = Saved::default();
    let Ok(text) = std::fs::read_to_string(path) else {
        return out;
    };
    for line in text.lines() {
        let Some((k, v)) = line.split_once('=') else {
            continue;
        };
        let v = v.trim();
        match k.trim() {
            "dark" => {
                if let Ok(b) = v.parse() {
                    out.dark = b;
                }
            }
            "machine_name" => {
                let clean: String = v.chars().filter(|c| !c.is_control()).take(36).collect();
                let clean = clean.trim();
                if !clean.is_empty() {
                    out.machine_name = clean.to_owned();
                }
            }
            "grid" => {
                if let Ok(n) = v.parse::<usize>()
                    && matches!(n, 3 | 5 | 9)
                {
                    out.grid = n;
                }
            }
            "bed_temp" => {
                if let Ok(t) = v.parse::<u16>() {
                    out.bed_temp = t.clamp(50, 80);
                }
            }
            "jog_speed_xy" => {
                if let Ok(s) = v.parse::<u16>()
                    && JOG_SPEEDS[0].contains(&s)
                {
                    out.jog_speed[0] = s;
                }
            }
            "jog_speed_z" => {
                if let Ok(s) = v.parse::<u16>()
                    && JOG_SPEEDS[1].contains(&s)
                {
                    out.jog_speed[1] = s;
                }
            }
            "idle_minutes" => {
                if let Ok(minutes) = v.parse()
                    && IDLE_MINUTES.contains(&minutes)
                {
                    out.idle_minutes = minutes;
                }
            }
            "standby_default" => out.standby_default = v == "true",
            "standby_delay" => {
                if let Ok(seconds) = v.parse()
                    && STANDBY_DELAYS.contains(&seconds)
                {
                    out.standby_delay = seconds;
                }
            }
            "remote_enabled" => out.remote_enabled = v == "true",
            // Stored keys are opaque credentials. Only the generator chooses a format.
            "remote_key"
                if (19..=32).contains(&v.len())
                    && v.split('-').all(|part| {
                        !part.is_empty() && part.bytes().all(|b| b.is_ascii_alphanumeric())
                    }) =>
            {
                out.remote_key = v.into();
            }
            "brightness" => {
                if let Ok(b @ 0..=100) = v.parse() {
                    out.brightness = b;
                }
            }
            _ => {}
        }
    }
    out.remote_enabled &= !out.remote_key.is_empty();
    out
}

pub fn save_to(path: &Path, saved: &Saved) -> std::io::Result<()> {
    let parent = path
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or(Path::new("."));
    fs::create_dir_all(parent)?;
    let clean_name: String = saved
        .machine_name
        .chars()
        .filter(|c| !c.is_control())
        .take(36)
        .collect();
    let body = format!(
        "dark={}\nmachine_name={}\ngrid={}\nbed_temp={}\njog_speed_xy={}\njog_speed_z={}\nbrightness={}\nstandby_default={}\nstandby_delay={}\nidle_minutes={}\nremote_enabled={}\nremote_key={}\n",
        saved.dark,
        clean_name.trim(),
        saved.grid,
        saved.bed_temp.clamp(50, 80),
        saved.jog_speed[0],
        saved.jog_speed[1],
        saved.brightness,
        saved.standby_default,
        saved.standby_delay,
        saved.idle_minutes,
        saved.remote_enabled,
        saved.remote_key,
    );
    // The configuration now contains a bearer key. tempfile creates a private file.
    let mut file = tempfile::NamedTempFile::new_in(parent)?;
    file.write_all(body.as_bytes())?;
    file.as_file().sync_all()?;
    file.persist(path)?;
    fs::File::open(parent)?.sync_all()
}

#[test]
fn remote_access_requires_a_valid_persisted_key() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("settings.conf");
    for remote_key in [new_remote_key().unwrap(), "0123456789abcdef".repeat(2)] {
        let settings = Saved {
            remote_enabled: true,
            remote_key,
            ..Saved::default()
        };
        save_to(&path, &settings).unwrap();
        let loaded = load_from(&path);
        assert!(loaded.remote_enabled && loaded.remote_key == settings.remote_key);
    }
    for invalid in [
        "",
        "short",
        "not a valid key for the API",
        "broken--part-in-value",
    ] {
        fs::write(
            &path,
            format!("remote_enabled=true\nremote_key={invalid}\n"),
        )
        .unwrap();
        assert!(!load_from(&path).remote_enabled);
    }
}
