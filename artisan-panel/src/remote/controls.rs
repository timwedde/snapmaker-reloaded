//! Typed controls only. The printer loop validates each action against live
//! device state and the local panel's own interaction state.
use super::{Api, ApiError};
use crate::service::{Action, Control};
use axum::{
    Json,
    extract::{FromRequest, Request, State},
    http::StatusCode,
};
use serde_json::{Value, json};
use std::time::{Duration, Instant};
use tokio::time::timeout;

pub(super) async fn mesh(State(api): State<Api>) -> Json<Value> {
    let saved = api.printer.status.borrow().status.saved_mesh.clone();
    Json(json!({"result": saved.as_deref()}))
}

pub(super) async fn apply(
    State(api): State<Api>,
    request: Request,
) -> Result<Json<Value>, ApiError> {
    execute(&api, async {
        Json::<Control>::from_request(request, &api)
            .await
            .map(|Json(op)| op)
            .map_err(|_| ApiError::bad_request("Invalid printer control"))
    })
    .await
    .map(Json)
}

pub(super) async fn execute(
    api: &Api,
    operation: impl Future<Output = Result<Control, ApiError>>,
) -> Result<Value, ApiError> {
    // Don't wait in line behind another browser gesture or inherit a new
    // print phase while the body is arriving. The hold expires with the reply.
    let issued = Instant::now();
    let _slot = api
        .controls
        .try_acquire()
        .map_err(|_| ApiError::new(StatusCode::CONFLICT, "Another control is in progress"))?;
    let (phase, controls_ready) = {
        let snapshot = api.printer.status.borrow();
        (snapshot.status.phase, snapshot.controls_ready)
    };
    let operation = timeout(Duration::from_secs(2), operation)
        .await
        .map_err(|_| ApiError::new(StatusCode::REQUEST_TIMEOUT, "Control request expired"))??;
    if !controls_ready
        && !(matches!(operation, Control::WakeNow {}) && phase == crate::machine::Phase::Standby)
    {
        return Err(ApiError::new(
            StatusCode::CONFLICT,
            "Printer controls unavailable",
        ));
    }
    api.request(Action::Control {
        operation,
        issued,
        phase,
    })
    .await?;
    Ok(json!("ok"))
}

#[cfg(test)]
#[tokio::test]
async fn controls_require_authentication_and_serialize_until_acknowledged() {
    use crate::service::{Snapshot, test_printer};
    use axum::body::Body;
    use tower::ServiceExt;
    let snapshot = Snapshot {
        controls_ready: true,
        ..Default::default()
    };
    let (printer, requests) = test_printer(Default::default(), snapshot);
    let api = super::routes(printer, "test-key".into());
    let post = |key: &str, data: Value| {
        api.clone().oneshot(
            axum::http::Request::post("/printer/controls")
                .header("Content-Type", "application/json")
                .header("X-Api-Key", key)
                .body(Body::from(data.to_string()))
                .unwrap(),
        )
    };
    let jog = json!({"action":"jog","axis":"x","mm":10});
    assert_eq!(
        post("", jog.clone()).await.unwrap().status(),
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        post("test-key", json!({"action":"home","script":"G28"}))
            .await
            .unwrap()
            .status(),
        StatusCode::BAD_REQUEST
    );
    let first = tokio::spawn(post("test-key", jog.clone()));
    let request =
        tokio::task::spawn_blocking(move || requests.recv_timeout(Duration::from_secs(3)).unwrap())
            .await
            .unwrap();
    assert_eq!(
        post("test-key", jog).await.unwrap().status(),
        StatusCode::CONFLICT
    );
    request.reply.send(Err("Jog expired".into())).unwrap();
    assert_eq!(first.await.unwrap().unwrap().status(), StatusCode::CONFLICT);
}
