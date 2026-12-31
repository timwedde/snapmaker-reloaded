//! Moonraker's gcodes root maps to the local, non-USB library only.
mod previews;
use super::{Api, ApiError};
use crate::{gcode, service::Action};
use axum::{
    Json, Router,
    extract::{DefaultBodyLimit, Multipart, Path as RoutePath, Query, State},
    http::{StatusCode, Uri},
    routing::{get, post},
};
pub(super) use previews::Previews;
use serde_json::{Value, json};
use std::{
    collections::HashMap,
    fs, io,
    path::{Path, PathBuf},
    time::{SystemTime, UNIX_EPOCH},
};
use tempfile::TempPath;
use tokio::{io::AsyncWriteExt, sync::OwnedSemaphorePermit, task::spawn_blocking};

type Result<T> = std::result::Result<T, ApiError>;
const OCTOPRINT_UPLOAD: &str = "/api/files/local";
const FILE_LIMIT: usize = 512 * 1024 * 1024;
const MAX_DEPTH: usize = 12;
static READS: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(2);

pub(super) fn routes() -> Router<Api> {
    let mut router = Router::new();
    for (path, method) in [
        ("/server/files/list", "server.files.list"),
        ("/server/files/metadata", "server.files.metadata"),
        ("/server/files/directory", "server.files.get_directory"),
    ] {
        let handle = move |State(api): State<Api>,
                           Query(fields): Query<HashMap<String, String>>| async move {
            let result = rpc(&api, method, &json!(fields)).await?;
            Ok::<_, ApiError>(Json(json!({"result":result})))
        };
        router = router.route(path, get(handle));
    }
    let uploads = post(upload).layer(DefaultBodyLimit::max(FILE_LIMIT + 65536));
    router
        .route("/server/files/thumbnail", get(previews::image))
        .route(
            "/server/files/gcodes/{*path}",
            get(previews::relative_image).delete(remove),
        )
        .route("/server/files/move", post(move_file))
        .route("/printer/print/start", post(start))
        .layer(DefaultBodyLimit::max(super::REQUEST_LIMIT))
        .route("/server/files/upload", uploads.clone())
        .route(OCTOPRINT_UPLOAD, uploads)
}

fn invalid(message: impl Into<String>) -> ApiError {
    ApiError::new(StatusCode::BAD_REQUEST, message)
}

fn storage(e: io::Error) -> ApiError {
    let code = match e.kind() {
        io::ErrorKind::NotFound => StatusCode::NOT_FOUND,
        io::ErrorKind::StorageFull => StatusCode::INSUFFICIENT_STORAGE,
        _ => StatusCode::INTERNAL_SERVER_ERROR,
    };
    ApiError::new(code, format!("G-code library: {e}"))
}

async fn blocking<T: Send + 'static>(
    work: impl FnOnce() -> Result<T> + Send + 'static,
) -> Result<T> {
    spawn_blocking(work)
        .await
        .map_err(|_| ApiError::new(StatusCode::INTERNAL_SERVER_ERROR, "Library worker stopped"))?
}

// Even a quick metadata request may involve a large thumbnail. Do not let
// concurrent readers saturate the printer's worker pool.
pub(super) async fn read<T: Send + 'static>(
    work: impl FnOnce() -> Result<T> + Send + 'static,
) -> Result<T> {
    let permit = READS
        .try_acquire()
        .map_err(|_| ApiError::new(StatusCode::TOO_MANY_REQUESTS, "Library busy"))?;
    blocking(move || {
        let _guard = permit;
        work()
    })
    .await
}

fn permit(api: &Api) -> Result<OwnedSemaphorePermit> {
    api.upload.clone().try_acquire_owned().map_err(|_| {
        ApiError::new(
            StatusCode::CONFLICT,
            "Another file is being uploaded or checked",
        )
    })
}

fn validate(path: &str) -> Result<()> {
    if path.len() > 1024
        || path.split('/').count() > MAX_DEPTH
        || path.split('/').any(|s| {
            s.is_empty()
                || s.len() > 255
                || s.starts_with('.')
                || s.trim() != s
                || s.contains(['\\', ':'])
                || s.chars().any(char::is_control)
        })
    {
        return Err(invalid("Invalid library path"));
    }
    Ok(())
}

fn file_name(relative: &str) -> Result<(&str, &str)> {
    validate(relative)?;
    let (parent, name) = relative.rsplit_once('/').unwrap_or(("", relative));
    if name.len() > 127 || !gcode::fdm(Path::new(name)) {
        return Err(invalid(
            "Expected a .gcode or .gco filename up to 127 bytes",
        ));
    }
    Ok((parent, name))
}

fn directory(root: &Path, relative: &str, create: bool) -> Result<PathBuf> {
    if relative.is_empty() {
        return Ok(root.into());
    }
    validate(relative)?;
    let mut path = root.to_owned();
    for component in relative.split('/') {
        path.push(component);
        if create
            && let Err(e) = fs::create_dir(&path)
            && e.kind() != io::ErrorKind::AlreadyExists
        {
            return Err(storage(e));
        }
        if !path.symlink_metadata().map_err(storage)?.is_dir() {
            return Err(invalid("Expected a library directory"));
        }
    }
    Ok(path)
}

pub(super) fn existing(root: &Path, relative: &str) -> Result<PathBuf> {
    let (parent, name) = file_name(relative)?;
    let path = directory(root, parent, false)?.join(name);
    let meta = path.symlink_metadata().map_err(storage)?;
    if !meta.is_file() || meta.len() > FILE_LIMIT as u64 {
        return Err(invalid("Expected a regular G-code file up to 512 MiB"));
    }
    Ok(path)
}

fn timestamp(time: Option<SystemTime>) -> f64 {
    time.and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map_or(0., |d| d.as_secs_f64())
}

fn listing(root: &Path, folder: &str, recursive: bool) -> Result<Value> {
    let mut pending = vec![folder.to_owned()];
    let mut files = Vec::new();
    let mut dirs = Vec::new();
    let mut count = 0;
    while let Some(dir) = pending.pop() {
        let path = directory(root, &dir, false)?;
        for entry in path.read_dir().map_err(storage)? {
            count += 1;
            if count > 10_000 {
                return Err(invalid("Library listing exceeds 10000 entries"));
            }
            let entry = entry.map_err(storage)?;
            let Ok(name) = entry.file_name().into_string() else {
                continue;
            };
            let rel = if dir.is_empty() {
                name.clone()
            } else {
                format!("{dir}/{name}")
            };
            if validate(&rel).is_err() {
                continue;
            }
            let meta = entry.metadata().map_err(storage)?;
            let modified = timestamp(meta.modified().ok());
            if meta.is_dir() {
                if recursive {
                    pending.push(rel)
                } else {
                    dirs.push(json!({"dirname":name,"modified":modified,"size":meta.len(),"permissions":"rw"}))
                }
            } else if meta.is_file() && gcode::fdm(&entry.path()) {
                let mut file = json!({"modified":modified,"size":meta.len(),"permissions":"rw"});
                if recursive {
                    file["path"] = json!(rel)
                } else {
                    file["filename"] = json!(name)
                }
                files.push(file);
            }
        }
    }
    if recursive {
        Ok(Value::Array(files))
    } else {
        let disk = usage(root)?;
        Ok(json!({
            "dirs":dirs, "files":files,
            "disk_usage": {
                "total": disk.f_blocks * disk.f_frsize,
                "used": disk.f_blocks.saturating_sub(disk.f_bfree) * disk.f_frsize,
                "free": disk.f_bavail * disk.f_frsize
            },
            "root_info":{"name":"gcodes","permissions":"rw"}
        }))
    }
}

async fn remove(State(api): State<Api>, RoutePath(path): RoutePath<String>) -> Result<Json<Value>> {
    let result = edit(&api, &path, None).await?;
    Ok(Json(json!({"result":result})))
}

async fn move_file(State(api): State<Api>, Json(params): Json<Value>) -> Result<Json<Value>> {
    let result = rpc(&api, "server.files.move", &params).await?;
    Ok(Json(json!({"result":result})))
}

fn relative(value: &Value) -> Result<&str> {
    value
        .as_str()
        .and_then(|path| path.strip_prefix("gcodes/"))
        .ok_or_else(|| invalid("Expected gcodes root"))
}

async fn edit(api: &Api, source: &str, dest: Option<&str>) -> Result<Value> {
    let _guard = permit(api)?;
    let (parent, name) = file_name(source)?;
    let destination = if let Some(target) = dest {
        let (folder, _) = file_name(target)?;
        if folder != parent {
            return Err(invalid("Rename within the original folder"));
        }
        Some(api.printer.root.join(target))
    } else {
        None
    };
    let root = api.printer.root.clone();
    let name = name.to_owned();
    let filename = source.to_owned();
    let entry = blocking(move || {
        let path = existing(&root, &filename)?;
        let meta = path.symlink_metadata().map_err(storage)?;
        Ok(gcode::Entry {
            name,
            path,
            folder: false,
            size: meta.len(),
            modified: meta.modified().ok(),
            children: None,
        })
    })
    .await?;
    let item = |path: &str| {
        json!({"root":"gcodes","path":path,"size":entry.size,
        "modified":timestamp(entry.modified),"permissions":"rw"})
    };
    let result = if let Some(target) = dest {
        json!({"action":"move_file","item":item(target),"source_item":item(source)})
    } else {
        json!({"action":"delete_file","item":item(source)})
    };
    api.request(Action::Edit { entry, destination }).await?;
    Ok(result)
}

async fn start(
    State(api): State<Api>,
    Query(query): Query<HashMap<String, String>>,
    body: Option<Json<Value>>,
) -> Result<Json<Value>> {
    let params = body.map_or_else(|| json!(query), |Json(v)| v);
    let result = rpc(&api, "printer.print.start", &params).await?;
    Ok(Json(json!({"result":result})))
}

pub(super) async fn rpc(api: &Api, method: &str, params: &Value) -> Result<Value> {
    let root = api.printer.root.clone();
    match method {
        "server.files.list" if params.get("root").is_none_or(|v| v == "gcodes") => {
            read(move || listing(&root, "", true)).await
        }
        "server.files.get_directory" => {
            let path = params
                .get("path")
                .map_or(Some("gcodes"), Value::as_str)
                .ok_or_else(|| invalid("Invalid path"))?;
            let dir = if path == "gcodes" {
                ""
            } else {
                path.strip_prefix("gcodes/")
                    .ok_or_else(|| invalid("Expected gcodes root"))?
            };
            let dir = dir.to_owned();
            read(move || listing(&root, &dir, false)).await
        }
        "server.files.move" => {
            edit(
                api,
                relative(&params["source"])?,
                Some(relative(&params["dest"])?),
            )
            .await
        }
        "server.files.delete_file" => edit(api, relative(&params["path"])?, None).await,
        "server.files.metadata" | "printer.print.start" => {
            let filename = params["filename"]
                .as_str()
                .ok_or_else(|| invalid("Missing filename"))?
                .to_owned();
            if method == "server.files.metadata" {
                return Ok(previews::get_preview(api, filename).await?.metadata.clone());
            }
            start_file(api, filename, None).await
        }
        _ => Err(invalid("Unsupported library operation or root")),
    }
}

pub(super) async fn start_file(
    api: &Api,
    filename: String,
    previous: Option<crate::history::Record>,
) -> Result<Value> {
    let root = api.printer.root.clone();
    let guard = permit(api)?;
    let (action, _permit) = blocking(move || {
        let path = existing(&root, &filename)?;
        let (info, mode) = gcode::review(&path).map_err(invalid)?;
        if previous.is_some_and(|r| !r.matches(info.revision, info.identity)) {
            return Err(ApiError::new(
                StatusCode::CONFLICT,
                "The original print file changed",
            ));
        }
        Ok((
            Action::Start {
                path,
                info,
                whole: mode.map_err(invalid)?,
            },
            guard,
        ))
    })
    .await?;
    api.request(action).await?;
    Ok(json!("ok"))
}

fn usage(root: &Path) -> Result<rustix::fs::StatVfs> {
    rustix::fs::statvfs(root).map_err(|e| storage(e.into()))
}

impl From<axum::extract::multipart::MultipartError> for ApiError {
    fn from(e: axum::extract::multipart::MultipartError) -> Self {
        Self::new(e.status(), e.body_text())
    }
}

// Artisan sdcardfs rejects both RENAME_NOREPLACE and hard links. Serialize
// the name check and same-volume rename with panel renames and deletions.
fn publish(root: &Path, relative: &str, staged: TempPath) -> Result<PathBuf> {
    let _guard = gcode::LIBRARY_WRITE.lock().unwrap();
    let (parent, name) = file_name(relative)?;
    let dir = directory(root, parent, true)?;
    let (stem, ext) = name.rsplit_once('.').unwrap();
    for index in 1..=1000 {
        let candidate = if index == 1 {
            name.to_owned()
        } else {
            format!("{stem} ({index}).{ext}")
        };
        if candidate.len() > 127 {
            break;
        }
        let path = dir.join(candidate);
        match path.symlink_metadata() {
            Ok(_) => continue,
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                staged.persist(&path).map_err(|e| storage(e.error))?;
                return Ok(path);
            }
            Err(e) => return Err(storage(e)),
        }
    }
    Err(ApiError::new(
        StatusCode::CONFLICT,
        "Choose a different filename",
    ))
}

async fn receive(root: &Path, mut form: Multipart) -> Result<(TempPath, String, bool)> {
    let mut fields = HashMap::new();
    let mut file = None;
    while let Some(mut part) = form.next_field().await? {
        let field = part
            .name()
            .ok_or_else(|| invalid("Missing field name"))?
            .to_owned();
        if field == "file" {
            if file.is_some() {
                return Err(invalid("Expected one file"));
            }
            let name = part
                .file_name()
                .ok_or_else(|| invalid("Missing filename"))?
                .to_owned();
            file_name(&name)?;
            let dir = root.to_owned();
            let (out, path, free) = blocking(move || {
                let disk = usage(&dir)?;
                let free = (disk.f_bavail * disk.f_frsize).saturating_sub(64 * 1024 * 1024);
                let (out, path) = tempfile::Builder::new()
                    .prefix(".upload-")
                    .suffix(".gcode")
                    .tempfile_in(dir)
                    .map_err(storage)?
                    .into_parts();
                Ok((out, path, free))
            })
            .await?;
            let mut out =
                tokio::io::BufWriter::with_capacity(128 * 1024, tokio::fs::File::from_std(out));
            let mut size = 0;
            while let Some(bytes) = part.chunk().await? {
                size += bytes.len();
                if size > FILE_LIMIT {
                    return Err(ApiError::new(
                        StatusCode::PAYLOAD_TOO_LARGE,
                        "File exceeds 512 MiB",
                    ));
                }
                if size as u64 > free {
                    return Err(ApiError::new(
                        StatusCode::INSUFFICIENT_STORAGE,
                        "Insufficient library space",
                    ));
                }
                out.write_all(&bytes).await.map_err(storage)?;
            }
            out.flush().await.map_err(storage)?;
            out.get_ref().sync_all().await.map_err(storage)?;
            file = Some((path, name));
        } else {
            if !matches!(field.as_str(), "root" | "path" | "print" | "plateindex")
                || fields.contains_key(&field)
                || part.file_name().is_some()
            {
                return Err(invalid("Unsupported or duplicate upload field"));
            }
            let mut value = Vec::new();
            while let Some(bytes) = part.chunk().await? {
                if value.len() + bytes.len() > 1024 {
                    return Err(invalid("Upload field too long"));
                }
                value.extend_from_slice(&bytes);
            }
            fields.insert(
                field,
                String::from_utf8(value).map_err(|_| invalid("Expected UTF-8 upload fields"))?,
            );
        }
    }
    let (path, name) = file.ok_or_else(|| invalid("Missing G-code file"))?;
    if fields.get("root").is_some_and(|s| s != "gcodes") {
        return Err(invalid("Expected gcodes root"));
    }
    let print = match fields
        .get("print")
        .map(|s| s.trim().to_ascii_lowercase())
        .as_deref()
    {
        Some("true" | "1") => true,
        None | Some("false" | "0") => false,
        _ => return Err(invalid("Invalid print flag")),
    };
    let folder = fields.get("path").map(String::as_str).unwrap_or("");
    if folder.starts_with('/') {
        return Err(invalid("Expected a relative folder"));
    }
    let folder = folder.strip_suffix('/').unwrap_or(folder);
    let relative = if folder.is_empty() {
        name
    } else {
        format!("{folder}/{name}")
    };
    file_name(&relative)?;
    Ok((path, relative, print))
}

async fn upload(
    State(api): State<Api>,
    uri: Uri,
    form: Multipart,
) -> Result<(StatusCode, Json<Value>)> {
    let guard = permit(&api)?;
    let root = &api.printer.root;
    let (staged, relative, print) = receive(root, form).await?;
    // A disconnected client drops the staged file. The heavy scan never
    // publishes or starts a job on its own, and retains the permit until done.
    let (staged, mut info, zone, _permit) = blocking(move || {
        let (info, zone) = gcode::review(&staged).map_err(invalid)?;
        Ok((staged, info, zone, guard))
    })
    .await?;
    let dir = root.clone();
    let (path, identity) = blocking(move || {
        let path = publish(&dir, &relative, staged)?;
        // Publication changes ctime on the original inode.
        let identity = gcode::identity(&path.symlink_metadata().map_err(storage)?);
        Ok((path, identity))
    })
    .await?;
    info.identity = identity;
    let relative = path.strip_prefix(root).unwrap().to_string_lossy();
    info.name = path.file_name().unwrap().to_string_lossy().into_owned();
    let response = if uri.path() == OCTOPRINT_UPLOAD {
        json!({
            "files": {"local": {"name": info.name, "path": relative, "origin": "local"}},
            "done": true
        })
    } else {
        json!({
            "item": {
                "root":"gcodes", "path":relative, "permissions":"rw",
                "size":info.revision.0,"modified":timestamp(info.revision.1)
            },
            "action":"create_file","print_started":print,"print_queued":false
        })
    };
    if print {
        let result = match zone {
            Ok(whole) => {
                api.request(Action::Start {
                    path: path.clone(),
                    info,
                    whole,
                })
                .await
            }
            Err(reason) => Err(invalid(reason)),
        };
        if let Err(e) = result {
            let _ = api.request(Action::Uploaded { path: path.clone() }).await;
            return Err(ApiError::new(
                e.status,
                format!(
                    "Saved {relative}. Could not confirm print start: {}",
                    e.message
                ),
            ));
        }
    } else {
        api.request(Action::Uploaded { path }).await?;
    }
    Ok((StatusCode::CREATED, Json(response)))
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;

    #[test]
    fn library_excludes_links_and_publishes_without_replacing_a_job() {
        let library = tempfile::tempdir().unwrap();
        let other = tempfile::tempdir().unwrap();
        let root = library.path();
        symlink(other.path(), root.join("outside")).unwrap();
        let upload = |filename: &str, data: &str| {
            let staged = tempfile::NamedTempFile::new_in(root)
                .unwrap()
                .into_temp_path();
            fs::write(&staged, data).unwrap();
            publish(root, filename, staged)
        };
        for name in [
            "outside/run.gcode",
            "../run.gcode",
            "a/../../run.gcode",
            "/run.gcode",
            "a\\run.gcode",
            ".hidden/run.gcode",
        ] {
            assert!(upload(name, "G1").is_err());
        }
        assert!(other.path().read_dir().unwrap().next().is_none());
        let first = upload("nested/run.gcode", "G1").ok().unwrap();
        let second = upload("nested/run.gcode", "G2").ok().unwrap();
        assert_eq!(fs::read(first).unwrap(), b"G1");
        assert_eq!(fs::read(second).unwrap(), b"G2");
        symlink(other.path().join("file.gcode"), root.join("link.gcode")).unwrap();
        assert!(existing(root, "link.gcode").is_err());
        assert_eq!(
            listing(root, "", true)
                .ok()
                .unwrap()
                .as_array()
                .unwrap()
                .len(),
            2
        );
    }
}
