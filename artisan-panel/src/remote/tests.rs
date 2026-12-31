use super::*;
use crate::service::{Snapshot, test_printer};
use axum::body::Body;
use tower::ServiceExt;

#[tokio::test]
async fn upload_rejects_partial_and_overlapping_transfers_before_admission() {
    let dir = tempfile::tempdir().unwrap();
    let (printer, requests) = test_printer(dir.path().into(), Snapshot::default());
    let app = routes(printer, "test-key".into());
    let upload = |key: &str, data: &str| {
        let body = format!(
            "--part\r\nContent-Disposition: form-data; name=\"file\"; filename=\"vase.gcode\"\r\n\r\n{data}"
        );
        let request = Request::post("/server/files/upload")
            .header("X-Api-Key", key)
            .header("Content-Type", "multipart/form-data; boundary=part")
            .body(Body::from(body))
            .unwrap();
        app.clone().oneshot(request)
    };
    let complete = "G1 X12\n\r\n--part--\r\n";
    assert_eq!(
        upload("wrong", complete).await.unwrap().status(),
        StatusCode::UNAUTHORIZED
    );
    for failure in ["G1 X12\n", "M3 S12\n\r\n--part--\r\n"] {
        assert_eq!(
            upload("test-key", failure).await.unwrap().status(),
            StatusCode::BAD_REQUEST
        );
    }
    assert!(dir.path().read_dir().unwrap().next().is_none());
    assert!(requests.try_recv().is_err());

    let existing = dir.path().join("vase.gcode");
    std::fs::write(&existing, "original").unwrap();
    let first = tokio::spawn(upload("test-key", complete));
    let pending =
        tokio::task::spawn_blocking(move || requests.recv_timeout(Duration::from_secs(5)).unwrap())
            .await
            .unwrap();
    let Action::Uploaded { path } = pending.action else {
        panic!("Upload unexpectedly started a print")
    };
    assert_eq!(std::fs::read_to_string(path).unwrap(), "G1 X12\n");
    assert_eq!(std::fs::read_to_string(existing).unwrap(), "original");
    assert_eq!(
        upload("test-key", complete).await.unwrap().status(),
        StatusCode::CONFLICT
    );
    pending.reply.send(Ok(())).unwrap();
    assert_eq!(first.await.unwrap().unwrap().status(), StatusCode::CREATED);
}

#[test]
fn subscriptions_emit_changed_fields_only_including_cleared_values() {
    let fields = objects::selection(
        &json!({"objects":{"extruder":["target"],"toolhead":["position"],"missing":null}}),
    )
    .unwrap();
    let mut snapshot = Snapshot::default();
    snapshot.status.xyz = Some([1., 2., 3.]);
    let mut previous = objects::read(&snapshot, &fields);
    snapshot.status.actual[0] = 100.;
    assert!(objects::delta(&mut previous, objects::read(&snapshot, &fields)).is_none());
    snapshot.status.xyz = None;
    snapshot.status.targets[0] = 210;
    assert_eq!(
        objects::delta(&mut previous, objects::read(&snapshot, &fields)),
        Some(json!({"extruder":{"target":210},"toolhead":{"position":null}}))
    );
}
