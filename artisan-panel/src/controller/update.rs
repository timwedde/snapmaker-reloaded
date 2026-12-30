//! The controller worker keeps exclusive ownership from preflight through reboot.
use super::*;
use crate::{
    firmware::{Package, Update},
    flash::{self, Product},
};
use std::{fs, path::Path, thread::sleep};

fn staging() -> PathBuf {
    #[cfg(target_os = "android")]
    return "/sdcard/Android/data/dev.snapmaker.artisanpanel.machine/files/Update".into();
    #[cfg(not(target_os = "android"))]
    PathBuf::from("Update")
}
pub(super) fn pending() -> PathBuf {
    #[cfg(target_os = "android")]
    return "/data/user_de/0/dev.snapmaker.artisanpanel.machine/files/controller-update".into();
    #[cfg(not(target_os = "android"))]
    PathBuf::from("./controller-update")
}

fn preflight(s: &mut Session) -> Result<Product, String> {
    if s.status.read_only
        || s.status.phase != Idle
        || s.job.is_some()
        || s.pending.is_some()
        || s.uncertain
    {
        return Err("A connected idle printer is required".into());
    }
    let product = flash::product(&s.request(1, 0x21, &[])?)
        .filter(|p| !p.bootloader && p.hardware != 255)
        .ok_or("Unknown A400 controller")?;
    s.require_state(0)?;
    let (head, bed, _) = telemetry::hardware(&s.request(1, 0x20, &[])?, true)?;
    if (head, bed) != (s.head, s.bed) || s.request(1, 0x3b, &[])? != [0, 0] {
        return Err("Check installed modules and emergency stop".into());
    }
    s.check_recovery()?;
    s.verify_faults()?;
    s.temperatures()?;
    if s.status.targets != [0; 3] {
        return Err("Turn off both nozzles and the bed first".into());
    }
    s.require_state(0)?;
    s.safe()?;
    Ok(product)
}

pub(super) fn review(s: &mut Session) -> Result<(), String> {
    let package = Package::load(&staging())?;
    let product = preflight(s)?;
    s.status.update = Some(package.review(product));
    Ok(())
}

pub(super) fn begin(s: &mut Session) -> Result<SessionEnd, String> {
    let package = Package::load(&staging())?;
    let product = preflight(s)?;
    if s.status.update != Some(package.review(product.clone())) {
        return Err("Update or printer changed. Review it again.".into());
    }
    package
        .journal(&pending(), product.serial)
        .map_err(|e| format!("Cannot save recovery copy: {e}"))?;
    // After committing the journal we must reconnect, even on a lost ACK.
    Ok(SessionEnd::Restart(s.ok(1, 7, &[2]).and_then(|_| {
        s.safe()?;
        write(&mut s.link, &product, &package, s.updates)
    })))
}

fn show(updates: &dyn Fn(&Status), update: Update) {
    updates(&Status {
        busy: true,
        update: Some(update),
        ..Status::default()
    });
}

fn write(
    link: &mut Link,
    product: &Product,
    package: &Package,
    updates: &dyn Fn(&Status),
) -> Result<(), String> {
    show(updates, Update::Writing(0));
    flash::transfer(link, product, package.image(), |n| {
        show(updates, Update::Writing(n))
    })
}

pub(super) fn reconnect(
    path: &Path,
    commands: &Receiver<Command>,
    updates: &dyn Fn(&Status),
    mut result: Result<(), String>,
) -> Result<Update, String> {
    let dir = pending();
    let serial = u32::from_le_bytes(
        fs::read(dir.join("serial"))
            .map_err(|e| e.to_string())?
            .try_into()
            .map_err(|_| "Invalid recovery record")?,
    );
    let package = Package::load(&dir)?;
    loop {
        show(updates, Update::Restarting);
        // Wait out the bootloader's transfer timeout before probing an interrupted write.
        sleep(Duration::from_secs(if result.is_ok() { 8 } else { 14 }));
        let probe = Link::open(path).and_then(|mut link| {
            let product = flash::identify(&mut link)?;
            if product.serial != serial || (!product.bootloader && product.hardware == 255) {
                return Err("Controller identity changed during update".into());
            }
            Ok((link, product))
        });
        let (mut link, product) = match probe {
            Ok(pair) => pair,
            Err(e) => {
                updates(&Status {
                    update: Some(Update::Retry(e)),
                    ..Status::default()
                });
                wait_for(commands, |c| matches!(c, Command::CheckController))?;
                continue;
            }
        };
        if product.bootloader {
            // No normal commands or automatic writes in the bootloader.
            updates(&Status {
                connected: true,
                update: Some(package.review(product.clone())),
                ..Status::default()
            });
            wait_for(commands, |c| matches!(c, Command::RecoverUpdate))?;
            result = write(&mut link, &product, &package, updates);
            continue;
        }
        let message = match result {
            Err(e) => format!(
                "Update unconfirmed. Controller reports {}. {e}",
                product.version
            ),
            Ok(()) if product.version != package.version() => format!(
                "Expected {} but controller reports {}",
                package.version(),
                product.version
            ),
            Ok(()) => {
                package.clean_staging(&staging());
                format!(
                    "Transfer complete · Controller reports {} · Sent {}",
                    product.version,
                    package.commit()
                )
            }
        };
        // Retire the entire record atomically before deleting its contents.
        let retired = tempfile::tempdir_in(dir.parent().unwrap()).map_err(|e| e.to_string())?;
        fs::rename(&dir, retired.path().join("finished")).map_err(|e| e.to_string())?;
        return Ok(Update::Report(message));
    }
}

fn wait_for(commands: &Receiver<Command>, accept: impl Fn(&Command) -> bool) -> Result<(), String> {
    while let Ok(command) = commands.recv() {
        if accept(&command) {
            return Ok(());
        }
    }
    Err("Controller recovery pending".into())
}
