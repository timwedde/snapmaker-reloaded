//! Only these compiled resources are public. The dashboard authenticates
//! against the same protected routes as slicers and other Moonraker clients.
use super::{Api, ApiError};
use axum::{
    Router,
    http::{HeaderMap, HeaderValue, header},
    response::{Html, IntoResponse, Response},
    routing::get,
};

const LICENSES: &str = include_str!(concat!(env!("OUT_DIR"), "/web/dist/licenses.txt"));
const HTML: &str = include_str!(concat!(env!("OUT_DIR"), "/web/dist/index.html"));
const JS: &[u8] = include_bytes!(concat!(env!("OUT_DIR"), "/web/dist/assets/app.js"));
const CSS: &[u8] = include_bytes!(concat!(env!("OUT_DIR"), "/web/dist/assets/app.css"));

pub(super) fn routes() -> Router<Api> {
    Router::new()
        .route("/", get(index))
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
