use super::{Api, ApiError, files};
use crate::{gcode, history::Record};
use axum::{
    Json, Router,
    extract::{Query, State},
    http::StatusCode,
    routing::{get, post},
};
use serde::Deserialize;
use serde_json::{Value, json};
use std::path::Path;

pub(super) fn routes() -> Router<Api> {
    Router::new()
        .route("/server/history/list", get(list))
        .route(
            "/server/history/totals",
            get(async |State(api): State<Api>| {
                totals(&api)
                    .await
                    .map(|result| Json(json!({"result":result})))
            }),
        )
        .route("/server/history/reprint", post(reprint))
        .layer(axum::extract::DefaultBodyLimit::max(super::REQUEST_LIMIT))
}

#[derive(Default, Deserialize)]
struct Page {
    start: Option<usize>,
    limit: Option<usize>,
}
#[derive(Deserialize)]
struct ID {
    job_id: String,
}

async fn list(State(api): State<Api>, Query(page): Query<Page>) -> Result<Json<Value>, ApiError> {
    let result = listing(&api, page).await?;
    Ok(Json(json!({"result":result})))
}

pub(super) async fn rpc(api: &Api, params: &Value) -> Result<Value, ApiError> {
    let page = if params.is_null() {
        Page::default()
    } else {
        serde_json::from_value(params.clone())
            .map_err(|_| ApiError::bad_request("Expected numeric start and limit"))?
    };
    listing(api, page).await
}

pub(super) async fn totals(api: &Api) -> Result<Value, ApiError> {
    let history = api.printer.history.clone();
    files::read(move || {
        let totals = history
            .totals()
            .map_err(|e| ApiError::new(StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))?;
        Ok(json!({"job_totals":totals, "auxiliary_totals":[]}))
    })
    .await
}

fn available(root: &Path, record: &Record) -> bool {
    !record.job.usb
        && files::existing(root, &record.job.filename)
            .ok()
            .and_then(|path| path.symlink_metadata().ok())
            .is_some_and(|meta| {
                record.matches((meta.len(), meta.modified().ok()), gcode::identity(&meta))
            })
}

async fn listing(api: &Api, page: Page) -> Result<Value, ApiError> {
    let history = api.printer.history.clone();
    let root = api.printer.root.clone();
    files::read(move || {
        let (count, records) = history
            .page(page.start.unwrap_or(0), page.limit.unwrap_or(50).min(100))
            .map_err(|e| ApiError::new(StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))?;
        let jobs: Vec<_> = records
            .iter()
            .map(|r| {
                let mut job = json!(r.job);
                job["can_reprint"] = json!(available(&root, r));
                job
            })
            .collect();
        Ok(json!({"count":count,"jobs":jobs}))
    })
    .await
}

async fn reprint(State(api): State<Api>, Json(id): Json<ID>) -> Result<Json<Value>, ApiError> {
    let history = api.printer.history.clone();
    let root = api.printer.root.clone();
    let record = files::read(move || {
        let record = history
            .get(&id.job_id)
            .map_err(|_| ApiError::new(StatusCode::NOT_FOUND, "History entry unavailable"))?;
        if !available(&root, &record) {
            return Err(ApiError::new(
                StatusCode::CONFLICT,
                "The original local file is unavailable, changed or still printing",
            ));
        }
        Ok(record)
    })
    .await?;
    let result = files::start_file(&api, record.job.filename.clone(), Some(record)).await?;
    Ok(Json(json!({"result":result})))
}

#[tokio::test]
async fn authenticated_reprint_checks_the_recorded_file_before_starting() {
    use crate::{
        machine::{Phase, Status},
        service::{Action, Snapshot, test_printer},
    };
    use axum::{body::Body, extract::Request};
    use tower::ServiceExt;
    let dir = tempfile::tempdir().unwrap();
    let root = dir.path().canonicalize().unwrap();
    let path = root.join("part.gcode");
    std::fs::write(
        &path,
        "; printing object a\nG1 X150 Y150\nG1 X160 Y150 E1\n",
    )
    .unwrap();
    let info = gcode::inspect(&path).unwrap();
    let (printer, requests) = test_printer(root, Snapshot::default());
    let mut status = Status {
        connected: true,
        phase: Phase::Starting,
        ..Default::default()
    };
    printer.history.prepare(Path::new(""), false, &info);
    printer.history.observe(&status);
    status.phase = Phase::Complete;
    printer.history.observe(&status);
    let app = super::routes(printer, "test".into());
    let list = |key: &str| {
        app.clone().oneshot(
            Request::get("/server/history/list?limit=1")
                .header("X-Api-Key", key)
                .body(Body::empty())
                .unwrap(),
        )
    };
    assert_eq!(
        list("bad").await.unwrap().status(),
        StatusCode::UNAUTHORIZED
    );
    let bytes = axum::body::to_bytes(list("test").await.unwrap().into_body(), 4096)
        .await
        .unwrap();
    let data: Value = serde_json::from_slice(&bytes).unwrap();
    let job = &data["result"]["jobs"][0];
    assert_eq!(job["can_reprint"], true);
    let start = || {
        app.clone().oneshot(
            Request::post("/server/history/reprint")
                .header("Content-Type", "application/json")
                .header("X-Api-Key", "test")
                .body(Body::from(json!({"job_id":job["job_id"]}).to_string()))
                .unwrap(),
        )
    };
    let response = tokio::spawn(start());
    let request = tokio::task::spawn_blocking(move || {
        requests
            .recv_timeout(std::time::Duration::from_secs(5))
            .unwrap()
    })
    .await
    .unwrap();
    assert!(matches!(request.action, Action::Start { whole: false, .. }));
    request.reply.send(Ok(())).unwrap();
    assert_eq!(response.await.unwrap().unwrap().status(), StatusCode::OK);
    let old = std::fs::metadata(&path).unwrap();
    std::fs::remove_file(&path).unwrap();
    assert_eq!(start().await.unwrap().status(), StatusCode::CONFLICT);
    std::fs::write(&path, "G1 Y100").unwrap();
    #[cfg(unix)]
    {
        let file = std::fs::File::options().write(true).open(&path).unwrap();
        file.set_len(old.len()).unwrap();
        file.set_modified(old.modified().unwrap()).unwrap();
    }
    assert_eq!(start().await.unwrap().status(), StatusCode::CONFLICT);
}
