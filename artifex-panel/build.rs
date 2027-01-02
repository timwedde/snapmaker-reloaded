//! Build the dashboard in Cargo's private output directory. Desktop, Android
//! and a concurrent Vite dev server never share writable npm artifacts.
use std::{env, fs, path::Path, process::Command};

fn npm(dir: &Path, args: &[&str]) {
    let status = Command::new(if cfg!(windows) { "npm.cmd" } else { "npm" })
        .current_dir(dir)
        .args(args)
        .status()
        .expect("Install Node.js and npm to build the Artifex Panel dashboard");
    assert!(
        status.success(),
        "Dashboard build failed: npm {}",
        args.join(" ")
    );
}

fn copy(src: &Path, dst: &Path) {
    if src.is_dir() {
        fs::create_dir_all(dst).unwrap();
        for entry in fs::read_dir(src).unwrap() {
            let entry = entry.unwrap();
            copy(&entry.path(), &dst.join(entry.file_name()));
        }
    } else {
        fs::copy(src, dst).unwrap_or_else(|e| panic!("{}: {e}", src.display()));
    }
}

fn main() {
    let dir = std::path::PathBuf::from(env::var_os("OUT_DIR").unwrap()).join("web");
    fs::create_dir_all(&dir).unwrap();
    // Drop deleted source files while keeping installed packages on rebuild.
    if dir.join("src").exists() {
        fs::remove_dir_all(dir.join("src")).unwrap();
    }
    for file in [
        "package.json",
        "package-lock.json",
        "index.html",
        "public",
        "vite.config.ts",
        "tsconfig.json",
        "src",
    ] {
        let src = Path::new("web").join(file);
        println!("cargo:rerun-if-changed={}", src.display());
        copy(&src, &dir.join(file));
    }
    let stamp = dir.join("node_modules/.installed-inputs");
    let inputs = [
        fs::read(dir.join("package.json")).unwrap(),
        fs::read(dir.join("package-lock.json")).unwrap(),
    ]
    .concat();
    if fs::read(&stamp).ok().as_ref() != Some(&inputs) {
        npm(&dir, &["ci", "--include=dev", "--no-audit", "--no-fund"]);
        fs::write(stamp, inputs).unwrap();
    }
    npm(&dir, &["run", "build"]);
}
