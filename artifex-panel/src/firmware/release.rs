//! Discovery is read-only. Only a reviewed, authenticated release can stage payloads.
use super::{Asset, Manifest, Package, authenticate, platform, read};
use semver::Version;
use serde::Deserialize;
use std::{
    fs,
    path::{Path, PathBuf},
    sync::Arc,
};

const LATEST: &str = "https://api.github.com/repos/timwedde/artifex/releases/latest";
const DOWNLOAD: &str = "https://github.com/timwedde/artifex/releases/download";

#[derive(Debug, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub(super) struct Panel {
    application_id: String,
    pub(super) version: String,
    pub(super) version_code: i64,
    apk: Asset,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Source {
    GitHub,
    Usb(PathBuf),
}

#[derive(Debug, Deserialize)]
struct Latest {
    tag_name: String,
    body: Option<String>,
    draft: bool,
    prerelease: bool,
}

#[derive(Debug, PartialEq, Eq)]
struct Release {
    source: Source,
    signed: Vec<u8>,
    signature: Vec<u8>,
    manifest: Manifest,
    notes: String,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Offer {
    release: Arc<Release>,
    pub panel: bool,
    pub controller: bool,
    pub installed: String,
}

fn version(text: &str) -> Result<Version, String> {
    let v = Version::parse(text).map_err(|_| "Invalid release version")?;
    if !v.pre.is_empty() || !v.build.is_empty() {
        return Err("Expected a stable release".into());
    }
    Ok(v)
}

fn controller_version(text: &str) -> Result<Version, String> {
    let digits = text
        .strip_prefix(['V', 'v'])
        .ok_or("Unknown controller version")?;
    version(digits.split('-').next().unwrap())
}

fn io(e: std::io::Error) -> String {
    e.to_string()
}

pub fn workdir() -> PathBuf {
    crate::settings::path().with_file_name("software-update")
}

fn temporary() -> Result<tempfile::TempDir, String> {
    fs::create_dir_all(workdir()).map_err(io)?;
    tempfile::tempdir_in(workdir()).map_err(io)
}

fn github(url: &str, path: &Path, max: usize) -> Result<(), String> {
    platform::call(serde_json::json!({"action":"get","url":url,"file":path,"max":max}))?;
    Ok(())
}

pub fn usb() -> Result<Source, String> {
    let base = crate::app::library(true);
    let mut found = Vec::new();
    for entry in fs::read_dir(base)
        .map_err(|_| "Insert a USB drive first")?
        .flatten()
    {
        if !entry.file_type().is_ok_and(|t| t.is_dir()) {
            continue;
        }
        for dir in [entry.path(), entry.path().join("Update")] {
            if dir.join("manifest.json").is_file() {
                found.push(dir)
            }
        }
    }
    match found.len() {
        0 => Err("No manifest.json found at the USB root or in Update/.".into()),
        1 => Ok(Source::Usb(found.remove(0))),
        _ => Err("Leave only one USB release connected.".into()),
    }
}

impl Source {
    fn copy(&self, tag: &str, dir: &Path, name: &str, limit: usize) -> Result<(), String> {
        let dest = dir.join(name);
        match self {
            Self::GitHub => github(&format!("{DOWNLOAD}/{tag}/{name}"), &dest, limit),
            Self::Usb(root) => {
                use std::io::Read;
                let path = root.join(name);
                if !path
                    .symlink_metadata()
                    .is_ok_and(|m| m.is_file() && m.len() <= limit as u64)
                {
                    return Err(format!("Missing or oversized USB file: {name}"));
                }
                let mut src = fs::File::open(path).map_err(io)?.take(limit as u64 + 1);
                let mut file = fs::File::create(dest).map_err(io)?;
                if std::io::copy(&mut src, &mut file).map_err(io)? > limit as u64 {
                    return Err("USB file changed during copy".into());
                }
                Ok(())
            }
        }
    }
}

pub fn check(source: Source, installed: String, code: i64) -> Result<Offer, String> {
    let temp = temporary()?;
    let dir = temp.path();
    let (tag, notes) = if source == Source::GitHub {
        let path = dir.join("latest.json");
        github(LATEST, &path, 512 * 1024)?;
        let latest: Latest = serde_json::from_slice(&read(&path, 512 * 1024)?)
            .map_err(|_| "Invalid GitHub release information")?;
        if latest.draft || latest.prerelease {
            return Err("No stable release available".into());
        }
        version(
            latest
                .tag_name
                .strip_prefix('v')
                .ok_or("Invalid release tag")?,
        )?;
        (
            latest.tag_name,
            latest
                .body
                .unwrap_or_default()
                .chars()
                .take(12000)
                .collect(),
        )
    } else {
        (String::new(), String::new())
    };
    source.copy(&tag, dir, "manifest.json", 16384)?;
    source.copy(&tag, dir, "manifest.json.sig", 64)?;
    let signed = read(&dir.join("manifest.json"), 16384)?;
    let signature = read(&dir.join("manifest.json.sig"), 64)?;
    let manifest = authenticate(&signed, &signature)?;
    let (panel, controller) = candidates(&manifest, &tag, &installed, code)?;
    Ok(Offer {
        release: Arc::new(Release {
            source,
            signed,
            signature,
            manifest,
            notes,
        }),
        panel,
        controller,
        installed,
    })
}

fn candidates(m: &Manifest, tag: &str, installed: &str, code: i64) -> Result<(bool, bool), String> {
    let panel = match (&m.touchscreen, &m.tag) {
        (Some(p), Some(v)) => {
            version(&p.version)?;
            if p.application_id != "dev.snapmaker.artisanpanel.machine"
                || p.version_code <= 0
                || *v != format!("v{}", p.version)
                || (!tag.is_empty() && tag != v)
                || p.apk.name != format!("Artifex-{v}.apk")
                || !(1..=128 * 1024 * 1024).contains(&p.apk.size)
            {
                return Err("Release does not match Artifex Panel".into());
            }
            p.version_code > code
        }
        (None, None) if tag.is_empty() => false,
        _ => return Err("Incomplete release manifest".into()),
    };
    let controller = controller_version(&m.controller.version)? > controller_version(installed)?;
    Ok((panel, controller))
}

impl Offer {
    pub fn notes(&self) -> &str {
        &self.release.notes
    }
    pub fn panel_version(&self) -> Option<&str> {
        self.release
            .manifest
            .touchscreen
            .as_ref()
            .map(|p| p.version.as_str())
    }
    pub fn controller_version(&self) -> &str {
        &self.release.manifest.controller.version
    }
    pub fn size(&self) -> usize {
        let m = &self.release.manifest;
        (if self.panel {
            m.touchscreen.as_ref().unwrap().apk.size
        } else {
            0
        }) + (if self.controller {
            m.controller.bundle.size
        } else {
            0
        })
    }
    pub fn online(&self) -> bool {
        self.release.source == Source::GitHub
    }

    pub fn stage(&self) -> Result<Staged, String> {
        let temp = temporary()?;
        let dir = temp.path();
        let r = &self.release;
        let m = &r.manifest;
        let tag = m.tag.as_deref().unwrap_or_default();
        let controller = if self.controller {
            let b = &m.controller.bundle;
            r.source.copy(tag, dir, &b.name, b.size)?;
            fs::write(dir.join("manifest.json"), &r.signed).map_err(io)?;
            fs::write(dir.join("manifest.json.sig"), &r.signature).map_err(io)?;
            Some(Package::load(dir)?)
        } else {
            None
        };
        let session = if self.panel {
            let p = m.touchscreen.as_ref().ok_or("Missing Panel metadata")?;
            r.source.copy(tag, dir, &p.apk.name, p.apk.size)?;
            let apk = dir.join(&p.apk.name);
            let id = platform::call(serde_json::json!({
                "action": "prepare", "file": apk, "size": p.apk.size,
                "version": p.version, "code": p.version_code, "sha256": p.apk.sha256,
            }))?;
            Some(id.parse::<i32>().map_err(|_| "Invalid Android session")?)
        } else {
            None
        };
        Ok(Staged {
            controller,
            session,
        })
    }
}

pub struct Staged {
    pub controller: Option<Package>,
    pub session: Option<i32>,
}

impl Drop for Staged {
    fn drop(&mut self) {
        if let Some(id) = self.session {
            let _ = platform::call(serde_json::json!({"action":"abandon","id":id}));
        }
    }
}

#[cfg(test)]
fn sample_manifest() -> Manifest {
    serde_json::from_value(serde_json::json!({
        "schema":1,"repository":"timwedde/artifex","target":"A400","commit":"0".repeat(40),
        "tag":"v1.2.0",
        "touchscreen":{"applicationId":"dev.snapmaker.artisanpanel.machine","version":"1.2.0","versionCode":64,
            "apk":{"name":"Artifex-v1.2.0.apk","size":1000,"sha256":"0".repeat(64)}},
        "controller":{"version":"V3.10.0",
            "image":{"name":"A400_MC_V3.10.0_20270101.bin","size":1000,"sha256":"1".repeat(64)},
            "bundle":{"name":"SM3_V3.10.0_20270101.bin","size":1048,"sha256":"2".repeat(64)}}
    })).unwrap()
}

#[cfg(test)]
pub(crate) fn sample_offer() -> Offer {
    Offer {
        release: Arc::new(Release {
            source: Source::GitHub,
            signed: vec![],
            signature: vec![],
            manifest: sample_manifest(),
            notes: "Release notes".into(),
        }),
        panel: true,
        controller: true,
        installed: "V3.0.0".into(),
    }
}

#[test]
fn selects_each_component_independently_and_binds_the_apk_to_the_tag() {
    let mut m = sample_manifest();
    for (running, code, expected) in [
        ("V3.9.9", 63, (true, true)),
        ("V3.10.0-1210", 63, (true, false)),
        ("v3.9.0", 64, (false, true)),
        ("V4.0.0", 65, (false, false)),
    ] {
        assert_eq!(candidates(&m, "v1.2.0", running, code).unwrap(), expected);
    }
    assert!(candidates(&m, "v2.0.0", "V3.0.0", 62).is_err());
    m.touchscreen.as_mut().unwrap().apk.name = "../other.apk".into();
    assert!(candidates(&m, "", "V3.0.0", 62).is_err());
}
