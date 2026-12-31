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

#[tokio::test]
async fn octo_klipper_probes_uploads_and_starts_with_the_same_key() {
    async fn body(response: Response) -> Value {
        let bytes = axum::body::to_bytes(response.into_body(), 4096)
            .await
            .unwrap();
        serde_json::from_slice(&bytes).unwrap()
    }
    let dir = tempfile::tempdir().unwrap();
    let (printer, requests) = test_printer(dir.path().into(), Snapshot::default());
    let app = routes(printer, "existing-key".into());
    for req in [
        Request::get("/api/version"),
        Request::post("/api/files/local"),
    ] {
        let response = app
            .clone()
            .oneshot(req.body(Body::empty()).unwrap())
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::UNAUTHORIZED);
    }
    let probe = Request::get("/api/version")
        .header("X-Api-Key", "existing-key")
        .body(Body::empty())
        .unwrap();
    let version = body(app.clone().oneshot(probe).await.unwrap()).await;
    assert!(version["api"].is_string());
    assert!(version["text"].as_str().unwrap().starts_with("OctoPrint"));

    let worker = tokio::task::spawn_blocking(move || {
        for print in [false, true, true] {
            let request = requests.recv_timeout(Duration::from_secs(5)).unwrap();
            match request.action {
                Action::Uploaded { .. } if !print => (),
                Action::Start { whole: false, .. } if print => (),
                _ => panic!("Wrong print action or bed zone"),
            }
            request.reply.send(Ok(())).unwrap();
        }
    });
    let plate = "--part\r\nContent-Disposition: form-data; name=\"plateindex\"\r\n\r\n1\r\n";
    for (print, folder, extra, expected) in [
        (false, "", "", "part.gcode"),
        (true, "jobs", "", "jobs/part.gcode"),
        (true, "jobs", plate, "jobs/part (2).gcode"),
    ] {
        let data = format!(
            "--part\r\nContent-Disposition: form-data; name=\"print\"\r\n\r\n{print}\r\n\
             --part\r\nContent-Disposition: form-data; name=\"path\"\r\n\r\n{folder}\r\n{extra}\
             --part\r\nContent-Disposition: form-data; name=\"file\"; filename=\"part.gcode\"\r\n\r\n\
             ; printing object part\nG1 X150 Y150\nG1 X160 Y160 E1\n\r\n--part--\r\n"
        );
        let upload = Request::post("/api/files/local")
            .header("X-Api-Key", "existing-key")
            .header("Content-Type", "multipart/form-data; boundary=part")
            .body(Body::from(data))
            .unwrap();
        let response = app.clone().oneshot(upload).await.unwrap();
        assert_eq!(response.status(), StatusCode::CREATED);
        let payload = body(response).await;
        assert_eq!(payload["done"], true);
        assert_eq!(payload["files"]["local"]["path"], expected);
        assert!(dir.path().join(expected).is_file());
    }
    worker.await.unwrap();
}

#[tokio::test]
async fn authenticated_preview_tracks_nested_gcode_and_its_replacement() {
    let dir = tempfile::tempdir().unwrap();
    let root = dir.path().canonicalize().unwrap();
    let (printer, requests) = test_printer(root.clone(), Snapshot::default());
    let app = routes(printer, "key".into());
    std::fs::create_dir(root.join("parts")).unwrap();
    let path = root.join("parts/job.gcode");
    let file = "; thumbnail begin 1x1 92\n; iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAAC0lEQVR4nGP4DwQACfsD/fteaysAAAAASUVORK5CYII=\n; thumbnail end\nG1 X1\n";
    std::fs::write(&path, file).unwrap();
    let get = |url: &str, key: &str| {
        app.clone().oneshot(
            Request::get(url)
                .header("X-Api-Key", key)
                .body(Body::empty())
                .unwrap(),
        )
    };
    let thumb = "/server/files/thumbnail?filename=parts%2Fjob.gcode";
    assert_eq!(
        get(thumb, "bad").await.unwrap().status(),
        StatusCode::UNAUTHORIZED
    );
    let response = get("/server/files/metadata?filename=parts%2Fjob.gcode", "key")
        .await
        .unwrap();
    let bytes = axum::body::to_bytes(response.into_body(), 4096)
        .await
        .unwrap();
    let metadata: Value = serde_json::from_slice(&bytes).unwrap();
    let name = metadata["result"]["thumbnails"][0]["relative_path"]
        .as_str()
        .unwrap();
    let response = get(&format!("/server/files/gcodes/parts/{name}"), "key")
        .await
        .unwrap();
    assert_eq!(response.headers()["Content-Type"], "image/png");
    let bytes = axum::body::to_bytes(response.into_body(), 4096)
        .await
        .unwrap();
    assert!(rune_codecs::png::decode_rgba8(&bytes, Default::default()).is_ok());
    std::fs::write(path, "G1 X2").unwrap();
    assert_eq!(
        get(thumb, "key").await.unwrap().status(),
        StatusCode::NOT_FOUND
    );
    assert!(requests.try_recv().is_err());
}
