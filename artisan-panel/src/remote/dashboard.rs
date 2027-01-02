//! Only these compiled resources are public. The dashboard authenticates
//! against the same protected routes as slicers and other Moonraker clients.
use super::{Api, ApiError};
use axum::{
    Json, Router,
    extract::State,
    http::{HeaderMap, HeaderValue, StatusCode, header},
    response::{Html, IntoResponse, Response},
    routing::{get, post},
};

use std::time::{Duration, Instant};
use subtle::ConstantTimeEq;

pub(super) const SESSION_IDLE: Duration = Duration::from_secs(90);

// Orca supplies its key on fetch, but not WebSocket messages or every upload.
// Sessions belong to this listener and disappear on disable or key rotation.
#[derive(Default)]
pub(super) struct Sessions(Vec<(String, Instant)>);

impl Sessions {
    pub(super) fn accept(&mut self, token: &[u8]) -> bool {
        self.0.retain(|(_, last)| last.elapsed() < SESSION_IDLE);
        for (value, last) in &mut self.0 {
            if bool::from(value.as_bytes().ct_eq(token)) {
                *last = Instant::now();
                return true;
            }
        }
        false
    }
}

async fn session(
    State(api): State<Api>,
    headers: HeaderMap,
) -> Result<Json<serde_json::Value>, ApiError> {
    let Some(key) = headers.get("x-api-key") else {
        return Ok(Json(serde_json::Value::Null));
    };
    if !api.valid_key(key.as_bytes()) {
        return Err(ApiError::new(StatusCode::UNAUTHORIZED, "API key required"));
    }
    let mut random = [0; 24];
    getrandom::fill(&mut random)
        .map_err(|_| ApiError::new(StatusCode::SERVICE_UNAVAILABLE, "Session unavailable"))?;
    let token = hex::encode(random);
    let mut sessions = api.sessions.lock().unwrap();
    if sessions.0.len() >= 2 * super::SOCKET_LIMIT {
        sessions.0.sort_by_key(|(_, last)| *last);
        sessions.0.remove(0);
    }
    sessions.0.push((token.clone(), Instant::now()));
    Ok(Json(serde_json::json!({"token":token})))
}

const LICENSES: &str = include_str!(concat!(env!("OUT_DIR"), "/web/dist/licenses.txt"));
const HTML: &str = include_str!(concat!(env!("OUT_DIR"), "/web/dist/index.html"));
const JS: &[u8] = include_bytes!(concat!(env!("OUT_DIR"), "/web/dist/assets/app.js"));
const CSS: &[u8] = include_bytes!(concat!(env!("OUT_DIR"), "/web/dist/assets/app.css"));

pub(super) fn routes() -> Router<Api> {
    Router::new()
        .route("/", get(index))
        .route(
            "/favicon.svg",
            get(async || {
                (
                    [(header::CONTENT_TYPE, "image/svg+xml")],
                    include_str!(concat!(env!("OUT_DIR"), "/web/dist/favicon.svg")),
                )
            }),
        )
        .route("/access/session", post(session))
        .route("/licenses.txt", get(async || LICENSES))
        .route(
            "/assets/app.js",
            get(async || {
                (
                    [(header::CONTENT_TYPE, "text/javascript; charset=utf-8")],
                    JS,
                )
            }),
        )
        .route(
            "/assets/app.css",
            get(async || ([(header::CONTENT_TYPE, "text/css; charset=utf-8")], CSS)),
        )
        .route(
            "/assets/IBMPlexMono-Bold.ttf",
            get(async || ([(header::CONTENT_TYPE, "font/ttf")], crate::app::MONO_BOLD)),
        )
}

// Restrict the explicit WebSocket CSP source to the same host as the page.
// Some browser engines don't include WebSockets under connect-src 'self'.
async fn index(headers: HeaderMap) -> Result<Response, ApiError> {
    let host = headers
        .get(header::HOST)
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.parse::<axum::http::uri::Authority>().ok())
        .filter(|authority| {
            let name = authority.host();
            !name.is_empty()
                && name
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'-' | b'_'))
                && (authority.as_str() == name
                    || authority.port_u16().is_some_and(|port| {
                        port > 0 && authority.as_str() == format!("{name}:{port}")
                    }))
        })
        .ok_or_else(|| ApiError::bad_request("Invalid printer address"))?;
    let policy = format!(
        "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; \
         img-src 'self' data: blob:; font-src 'self' data:; connect-src 'self' ws://{host}; \
         base-uri 'none'; form-action 'self'; frame-ancestors 'none'"
    );
    let mut response = Html(HTML).into_response();
    response.headers_mut().insert(
        header::CONTENT_SECURITY_POLICY,
        HeaderValue::from_str(&policy).unwrap(),
    );
    response.headers_mut().insert(
        header::REFERRER_POLICY,
        HeaderValue::from_static("no-referrer"),
    );
    Ok(response)
}

#[cfg(test)]
mod tests {
    use crate::{
        remote::routes,
        service::{Snapshot, test_printer},
    };
    use axum::{
        body::Body,
        http::{Request, StatusCode, header},
    };
    use tower::ServiceExt;

    #[tokio::test]
    async fn dashboard_credential_takes_precedence_over_slicer_injection() {
        let dir = tempfile::tempdir().unwrap();
        let (printer, _) = test_printer(dir.path().to_owned(), Snapshot::default());
        let app = routes(printer, "slicer-key".into());
        let open = |key: &str| {
            app.clone().oneshot(
                Request::post("/access/session")
                    .header("X-API-Key", key)
                    .body(Body::empty())
                    .unwrap(),
            )
        };
        assert_eq!(
            open("stale").await.unwrap().status(),
            StatusCode::UNAUTHORIZED
        );
        let response = open("slicer-key").await.unwrap();
        let bytes = axum::body::to_bytes(response.into_body(), 1024)
            .await
            .unwrap();
        let session: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
        let token = session["token"].as_str().unwrap();
        for (injected, explicit, expected) in [
            ("slicer-key", "wrong", StatusCode::UNAUTHORIZED),
            ("stale", "slicer-key", StatusCode::OK),
            ("slicer-key", token, StatusCode::OK),
            ("", token, StatusCode::OK),
        ] {
            let req = Request::get("/printer/info")
                .header("X-API-Key", injected)
                .header(header::AUTHORIZATION, format!("Bearer {explicit}"))
                .body(Body::empty())
                .unwrap();
            assert_eq!(app.clone().oneshot(req).await.unwrap().status(), expected);
        }
    }

    #[tokio::test]
    async fn only_compiled_assets_are_public_and_browser_requests_are_same_origin() {
        let dir = tempfile::tempdir().unwrap();
        let (printer, _) = test_printer(dir.path().to_owned(), Snapshot::default());
        let router = routes(printer, "test-key".to_owned());
        let get = |path: &str, host: &str, origin: &str| {
            let req = Request::get(path)
                .header(header::HOST, host)
                .header(header::ORIGIN, origin)
                .body(Body::empty())
                .unwrap();
            router.clone().oneshot(req)
        };
        for host in [
            "192.168.10.2:7125",
            "artisan.local:7125",
            "artisan.home.arpa:7125",
        ] {
            let origin = format!("http://{host}");
            let page = get("/", host, &origin).await.unwrap();
            assert_eq!(page.status(), StatusCode::OK);
            assert!(
                page.headers()[header::CONTENT_SECURITY_POLICY]
                    .to_str()
                    .unwrap()
                    .contains(&format!("ws://{host}"))
            );
            for (path, mime) in [
                ("/licenses.txt", "text/plain"),
                ("/assets/app.js", "text/javascript"),
                ("/assets/app.css", "text/css"),
                ("/assets/IBMPlexMono-Bold.ttf", "font/ttf"),
            ] {
                let resource = get(path, host, &origin).await.unwrap();
                assert_eq!(resource.status(), StatusCode::OK);
                assert!(
                    resource.headers()[header::CONTENT_TYPE]
                        .to_str()
                        .unwrap()
                        .starts_with(mime)
                );
            }
            assert_eq!(
                get("/assets/../settings.conf", host, &origin)
                    .await
                    .unwrap()
                    .status(),
                StatusCode::NOT_FOUND
            );
            assert_eq!(
                get("/printer/info", host, &origin).await.unwrap().status(),
                StatusCode::UNAUTHORIZED
            );
            for path in ["/websocket", "/printer/info"] {
                assert_eq!(
                    get(path, host, "http://elsewhere.local:7125")
                        .await
                        .unwrap()
                        .status(),
                    StatusCode::FORBIDDEN
                );
            }
        }
    }
}
