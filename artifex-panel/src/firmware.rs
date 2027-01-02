//! Release authentication shared by online, USB, ADB and recovery paths.
pub mod platform;
pub mod release;
use ed25519_dalek::{Signature, VerifyingKey, pkcs8::DecodePublicKey};
use serde::Deserialize;
use sha2::{Digest, Sha256};
use std::{
    fs,
    io::{Read, Write},
    path::Path,
};

const KEY: &str = include_str!("../../packaging/keys/release-ed25519.pub");
const MAX_BODY: usize = 448 * 1024;

#[derive(Debug, Deserialize, PartialEq, Eq)]
struct Manifest {
    schema: u8,
    repository: String,
    target: String,
    commit: String,
    controller: Controller,
    tag: Option<String>,
    touchscreen: Option<release::Panel>,
}

#[derive(Debug, Deserialize, PartialEq, Eq)]
struct Controller {
    version: String,
    bundle: Asset,
    image: Asset,
}

#[derive(Debug, Deserialize, PartialEq, Eq)]
struct Asset {
    name: String,
    size: usize,
    sha256: String,
}

impl Asset {
    fn matches(&self, bytes: &[u8]) -> bool {
        self.size == bytes.len() && self.sha256 == hex::encode(Sha256::digest(bytes))
    }
}

pub struct Package {
    manifest: Manifest,
    signed: Vec<u8>,
    signature: Vec<u8>,
    bundle: Vec<u8>,
}

fn read(path: &Path, max: usize) -> Result<Vec<u8>, String> {
    let file = fs::File::open(path).map_err(|e| match e.kind() {
        std::io::ErrorKind::NotFound => {
            "Missing update files. Stage a signed bundle over ADB.".to_string()
        }
        _ => format!("Cannot open update file: {e}"),
    })?;
    let mut bytes = vec![];
    file.take(max as u64 + 1)
        .read_to_end(&mut bytes)
        .map_err(|e| e.to_string())?;
    if bytes.len() > max {
        return Err("Oversized update file".into());
    }
    Ok(bytes)
}

fn authenticate(signed: &[u8], signature: &[u8]) -> Result<Manifest, String> {
    let key = VerifyingKey::from_public_key_pem(KEY).map_err(|_| "Invalid embedded release key")?;
    let sig = Signature::try_from(signature).map_err(|_| "Invalid signature length")?;
    key.verify_strict(signed, &sig)
        .map_err(|_| "Update signature verification failed")?;
    let manifest: Manifest =
        serde_json::from_slice(signed).map_err(|_| "Invalid release manifest")?;
    let c = &manifest.controller;
    if manifest.schema != 1
        || manifest.repository != "timwedde/artifex"
        || manifest.target != "A400"
        || manifest.commit.len() != 40
        || !manifest.commit.bytes().all(|b| b.is_ascii_hexdigit())
    {
        return Err("Not an Artifex A400 release".into());
    }
    let (version, date) = bundle_name(&c.bundle.name).ok_or("Invalid SM3 filename")?;
    if version != c.version {
        return Err("Controller version mismatch".into());
    }
    if c.image.name != format!("A400_MC_{}_{date}.bin", c.version) {
        return Err("Controller filenames disagree".into());
    }
    if c.bundle.size > 48 + 256 + MAX_BODY || c.bundle.size != c.image.size.saturating_add(48) {
        return Err("Invalid controller asset size".into());
    }
    Ok(manifest)
}

impl Package {
    pub fn load(dir: &Path) -> Result<Self, String> {
        let signed = read(&dir.join("manifest.json"), 16 * 1024)?;
        let signature = read(&dir.join("manifest.json.sig"), 64)?;
        let manifest = authenticate(&signed, &signature)?;
        let c = &manifest.controller;
        let bundle = read(&dir.join(&c.bundle.name), 48 + 256 + MAX_BODY)?;
        if bundle.len() < 48 + 256 + 10
            || !c.bundle.matches(&bundle)
            || !c.image.matches(&bundle[48..])
        {
            return Err("Controller file differs from signed manifest".into());
        }
        validate(&bundle, &c.version, &c.bundle.name)?;
        Ok(Self {
            manifest,
            signed,
            signature,
            bundle,
        })
    }

    // Only prune older staged bundles after a confirmed transfer. A new stage
    // publishes its manifest last, so never remove files newer than the manifest.
    pub fn clean_staging(&self, dir: &Path) {
        let manifest = dir.join("manifest.json");
        let Ok(published) = manifest.metadata().and_then(|m| m.modified()) else {
            return;
        };
        let Ok(files) = fs::read_dir(dir) else { return };
        if read(&manifest, 16 * 1024).as_deref() != Ok(self.signed.as_slice()) {
            return;
        }
        for file in files.flatten() {
            let name = file.file_name();
            let Some(name) = name.to_str() else { continue };
            if name == self.manifest.controller.bundle.name || bundle_name(name).is_none() {
                continue;
            }
            if file
                .metadata()
                .is_ok_and(|m| m.is_file() && m.modified().is_ok_and(|t| t < published))
            {
                let _ = fs::remove_file(file.path());
            }
        }
    }

    pub fn matches_panel(&self, code: i64) -> bool {
        self.manifest
            .touchscreen
            .as_ref()
            .is_some_and(|p| p.version_code == code && p.version == env!("CARGO_PKG_VERSION"))
    }
    pub fn image(&self) -> &[u8] {
        &self.bundle[48..]
    }
    pub fn version(&self) -> &str {
        &self.manifest.controller.version
    }
    pub fn commit(&self) -> &str {
        &self.manifest.commit[..10]
    }
    pub fn digest(&self) -> &str {
        &self.manifest.controller.image.sha256
    }

    // Publish the exact reviewed bytes and identity together, before the erase command.
    pub fn journal(&self, path: &Path, serial: u32) -> std::io::Result<()> {
        let root = path.parent().unwrap();
        fs::create_dir_all(root)?;
        let dir = tempfile::tempdir_in(root)?;
        for (name, data) in [
            ("manifest.json", self.signed.as_slice()),
            ("manifest.json.sig", &self.signature),
            (&self.manifest.controller.bundle.name, &self.bundle),
            ("serial", &serial.to_le_bytes()),
        ] {
            let mut f = fs::File::create(dir.path().join(name))?;
            f.write_all(data)?;
            f.sync_all()?;
        }
        fs::File::open(dir.path())?.sync_all()?;
        fs::rename(dir.path(), path)?;
        fs::File::open(root)?.sync_all()
    }
}

fn bundle_name(name: &str) -> Option<(&str, &str)> {
    let (version, date) = name
        .strip_prefix("SM3_")?
        .strip_suffix(".bin")?
        .split_once('_')?;
    let numbers = version.strip_prefix('V')?;
    let digits = |s: &str| !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit());
    (date.len() == 8
        && digits(date)
        && numbers.split('.').count() == 3
        && numbers.split('.').all(digits))
    .then_some((version, date))
}

fn checksum(bytes: &[u8]) -> u32 {
    let (pairs, tail) = bytes.as_chunks::<2>();
    !pairs
        .iter()
        .fold(tail.first().copied().unwrap_or(0) as u32, |sum, &word| {
            sum.wrapping_add(u16::from_be_bytes(word) as u32)
        })
}

fn validate(bundle: &[u8], version: &str, name: &str) -> Result<(), String> {
    let (outer, image) = bundle.split_at(48);
    let (header, body) = image.split_at(256);
    let field = |s: &[u8], expected: &str| s.split(|&v| v == 0).next() == Some(expected.as_bytes());
    let le = |i| u32::from_le_bytes(image[i..i + 4].try_into().unwrap());
    if outer[..2] != [0, 48]
        || !field(&outer[2..34], name.trim_end_matches(".bin"))
        || outer[34..44] != [0, 0, 0, 0, 1, 0, 0, 0, 0, 48]
        || outer[44..48] != (image.len() as u32).to_be_bytes()
        || &header[..21] != b"snapmaker update.bin\0"
        || header[21..24] != [1, 2, 0]
        || !field(&header[29..61], version)
        || le(83) != body.len() as u32
        || le(91) != 0x08010000
        || checksum(&header[..97]) != le(97)
        || checksum(body) != le(87)
    {
        return Err("Invalid A400 controller application or checksum".into());
    }
    let (stack, reset) = (le(256), le(260));
    if !(0x20000004..=0x20020000).contains(&stack)
        || stack % 4 != 0
        || reset & 1 == 0
        || !(0x08010008..0x08010000 + body.len() as u32).contains(&reset)
    {
        return Err("Invalid controller boot vectors".into());
    }
    Ok(())
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Update {
    Menu,
    Working(&'static str),
    Offer(release::Offer),
    Review {
        product: crate::flash::Product,
        target: String,
        commit: String,
        digest: String,
    },
    Writing(u8),
    Restarting,
    Retry(String),
    Report(String),
}

impl Package {
    pub fn review(&self, product: crate::flash::Product) -> Update {
        Update::Review {
            product,
            target: self.version().into(),
            commit: self.manifest.commit.clone(),
            digest: self.digest().into(),
        }
    }
}

#[test]
#[ignore = "set ARTISAN_RELEASE to a signed release directory"]
fn signed_recovery_copy() {
    let source = std::env::var_os("ARTISAN_RELEASE").unwrap();
    let package = Package::load(Path::new(&source)).unwrap();
    let temp = tempfile::tempdir().unwrap();
    let copy = temp.path().join("pending");
    package.journal(&copy, 123).unwrap();
    let saved = Package::load(&copy).unwrap();
    assert_eq!(saved.image(), package.image());
    assert_eq!(fs::read(copy.join("serial")).unwrap(), 123u32.to_le_bytes());
    let obsolete = copy.join("SM3_V0.0.1_20000101.bin");
    let other = copy.join("SM3_backup.bin");
    fs::File::create(&obsolete)
        .unwrap()
        .set_modified(std::time::UNIX_EPOCH)
        .unwrap();
    fs::write(&other, []).unwrap();
    package.clean_staging(&copy);
    assert!(!obsolete.exists() && other.exists());
    assert!(Package::load(&copy).is_ok());
    let manifest = copy.join("manifest.json");
    let mut changed = saved.signed;
    changed.push(b' ');
    fs::write(&manifest, changed).unwrap();
    assert!(Package::load(&copy).is_err());
    fs::write(manifest, package.signed).unwrap();
    let mut bundle = saved.bundle;
    *bundle.last_mut().unwrap() ^= 1;
    fs::write(copy.join(saved.manifest.controller.bundle.name), bundle).unwrap();
    assert!(Package::load(&copy).is_err());
}
