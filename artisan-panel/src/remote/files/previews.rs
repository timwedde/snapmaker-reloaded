//! Keep a bounded set of decoded metadata and original compressed PNGs. In
//! particular, fetching an image after its metadata need not re-scan the file.
use super::{Api, ApiError, Result, existing, invalid, read, storage, timestamp};
use crate::gcode;
use axum::{
    body::Bytes,
    extract::{Path as RoutePath, Query, State},
    http::{StatusCode, header},
    response::IntoResponse,
};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    collections::VecDeque,
    path::{Path, PathBuf},
    sync::Arc,
    time::SystemTime,
};

#[derive(Default)]
pub(crate) struct Previews(VecDeque<Arc<Preview>>);

pub(super) struct Preview {
    path: PathBuf,
    revision: (u64, Option<SystemTime>),
    identity: Option<gcode::Identity>,
    pub(super) metadata: Value,
    png: Option<Bytes>,
}
impl Previews {
    fn insert(&mut self, preview: Arc<Preview>) {
        self.0.retain(|p| p.path != preview.path);
        self.0.push_back(preview);
        let mut bytes = 0;
        for (i, p) in self.0.iter().rev().enumerate() {
            bytes += p.png.as_ref().map_or(0, Bytes::len);
            if i >= 32 || bytes > 8 * 1024 * 1024 {
                self.0.drain(..self.0.len() - i);
                break;
            }
        }
    }
}

pub(super) async fn get_preview(api: &Api, filename: String) -> Result<Arc<Preview>> {
    let root = api.printer.root.clone();
    let cache = api.previews.clone();
    read(move || {
        let path = existing(&root, &filename)?;
        let stat = path.symlink_metadata().map_err(storage)?;
        let revision = (stat.len(), stat.modified().ok());
        let identity = gcode::identity(&stat);
        {
            let cache = cache.lock().unwrap();
            for entry in &cache.0 {
                if entry.identity != identity {
                    continue;
                }
                if entry.path == path && entry.revision == revision {
                    return Ok(entry.clone());
                }
            }
        }
        let info = gcode::inspect(&path).map_err(invalid)?;
        let thumbnails: Vec<_> = info
            .thumbnail
            .iter()
            .map(|png| {
                // gcode::inspect has checked the PNG signature, IHDR and dimensions.
                let dimension = |i: usize| u32::from_be_bytes(png[i..i + 4].try_into().unwrap());
                json!({"width":dimension(16),"height":dimension(20),"size":png.len(),
                "relative_path":format!(".thumbs/{}.png",info.name)})
            })
            .collect();
        let metadata = json!({
            "filename": filename, "size": info.revision.0,
            "modified": timestamp(info.revision.1),
            "estimated_time": info.seconds.unwrap_or_default(),
            "object_height": info.object_height,"first_layer_height": info.first_layer_height,
            "layer_height": info.layer_height, "filament_total": info.filament_total.unwrap_or_default(), "filament_weight_total": info.grams,
            "layer_count": info.layers, "filament_type": info.material,
            "bed_temperature":info.bed, "nozzle_temperature": info.nozzle,
            "thumbnails": thumbnails
        });
        let preview = Arc::new(Preview {
            path,
            revision: info.revision,
            metadata,
            png: info.thumbnail.map(Bytes::from),
            identity,
        });
        cache.lock().unwrap().insert(preview.clone());
        Ok(preview)
    })
    .await
}

#[derive(Deserialize)]
pub(super) struct FileQuery {
    filename: String,
}

pub(super) async fn image(
    State(api): State<Api>,
    Query(query): Query<FileQuery>,
) -> Result<impl IntoResponse> {
    let preview = get_preview(&api, query.filename).await?;
    let png = preview
        .png
        .clone()
        .ok_or_else(|| ApiError::new(StatusCode::NOT_FOUND, "No embedded thumbnail"))?;
    Ok((
        [
            (header::CONTENT_TYPE, "image/png"),
            (header::CACHE_CONTROL, "private, no-store"),
        ],
        png,
    ))
}

// Moonraker resolves relative_path against the G-code's directory. The
// .thumbs directory is virtual; never open a client-supplied PNG on disk.
pub(super) async fn relative_image(
    api: State<Api>,
    RoutePath(path): RoutePath<String>,
) -> Result<impl IntoResponse> {
    let (parent, name) = path
        .rsplit_once("/.thumbs/")
        .map_or_else(
            || path.strip_prefix(".thumbs/").map(|n| ("", n)),
            |(p, n)| Some((p, n)),
        )
        .ok_or_else(|| ApiError::new(StatusCode::NOT_FOUND, "Expected a thumbnail"))?;
    let name = name
        .strip_suffix(".png")
        .filter(|s| !s.contains('/'))
        .ok_or_else(|| invalid("Invalid thumbnail"))?;
    let filename = Path::new(parent).join(name).to_string_lossy().into_owned();
    image(api, Query(FileQuery { filename })).await
}
