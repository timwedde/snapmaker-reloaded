//! The Artisan Android 10 boot service reads this override before user unlock.
use std::ffi::CStr;

const PROPERTY: &CStr = c"persist.sys.customanim.boot";
const SILENT: &CStr = c"/data/local/tmp/artisan-static-boot.zip";

pub fn enabled() -> Result<bool, &'static str> {
    let mut value = [0; libc::PROP_VALUE_MAX as usize];
    // SAFETY: the name is NUL-terminated and the buffer fits a bionic property.
    let len = unsafe { libc::__system_property_get(PROPERTY.as_ptr(), value.as_mut_ptr().cast()) };
    let path = &value[..len as usize];
    if path.is_empty() {
        Ok(true)
    } else if path == SILENT.to_bytes() {
        Ok(false)
    } else {
        Err("A different custom boot animation is configured. It will be left unchanged.")
    }
}

pub fn toggle() -> Result<bool, &'static str> {
    let was_enabled = enabled()?;
    let path = if was_enabled {
        std::fs::File::open(SILENT.to_str().unwrap())
            .map_err(|_| "Silent boot file missing. Run the machine installer to restore it.")?;
        SILENT
    } else {
        c""
    };
    // SAFETY: both arguments are static, NUL-terminated strings.
    let result = unsafe { libc::__system_property_set(PROPERTY.as_ptr(), path.as_ptr()) };
    if result != 0 || enabled()? == was_enabled {
        return Err("Android did not apply the startup video setting.");
    }
    Ok(!was_enabled)
}
