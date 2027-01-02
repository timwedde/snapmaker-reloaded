//! Moonraker subset. All printer mutations enter through the panel's command queue.
mod controls;
mod dashboard;
mod files;
mod history;
mod objects;
mod pairing;
mod scripts;
mod socket;
mod system;
mod telemetry;
#[cfg(test)]
mod tests;

use crate::service::{Action, Printer};
use axum::{
    Json, Router,
    extract::{DefaultBodyLimit, Query, Request, State},
    http::{HeaderMap, HeaderValue, StatusCode, header},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use serde_json::{Value, json};
use std::{
    collections::{HashMap, VecDeque},
    net::{Ipv4Addr, SocketAddr, UdpSocket},
    sync::{Arc, atomic::AtomicUsize},
    time::{Duration, Instant},
};
use subtle::ConstantTimeEq;
use tokio::{net::TcpListener, sync::Semaphore, time::timeout};

pub const PORT: u16 = 7125;
const SOCKET_LIMIT: usize = 8;
const REQUEST_LIMIT: usize = 64 * 1024;
const TEMP_WINDOW: Duration = Duration::from_secs(5 * 60);
const TEMP_CAPACITY: usize = 160;

type TempHistory = Arc<std::sync::Mutex<VecDeque<(Instant, [f32; 3])>>>;

#[derive(Clone)]
struct Api {
    printer: Printer,
    key: Arc<str>,
    sessions: Arc<std::sync::Mutex<dashboard::Sessions>>,
    pairing: Arc<std::sync::Mutex<pairing::Pairing>>,
    start: Instant,
    upload: Arc<Semaphore>,
    controls: Arc<Semaphore>,
    previews: Arc<std::sync::Mutex<files::Previews>>,
    sockets: Arc<Semaphore>,
    next_id: Arc<AtomicUsize>,
    temps: TempHistory,
}

#[derive(Debug)]
struct ApiError {
    status: StatusCode,
    message: String,
}

impl ApiError {
    fn new(status: StatusCode, message: impl Into<String>) -> Self {
        Self {
            status,
            message: message.into(),
        }
    }

    fn bad_request(message: &str) -> Self {
        Self::new(StatusCode::BAD_REQUEST, message)
    }
}

impl IntoResponse for ApiError {
    fn into_response(self) -> Response {
        (
            self.status,
            Json(json!({"error":{"code":self.status.as_u16(),"message":self.message}})),
        )
            .into_response()
    }
}

// Ask the local routing table which address it would use. UDP connect to
// this documentation-only destination sends no packets and needs no DNS.
pub fn lan_ip() -> Option<Ipv4Addr> {
    let socket = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0)).ok()?;
    socket.connect((Ipv4Addr::new(192, 0, 2, 1), 9)).ok()?;
    match socket.local_addr().ok()? {
        SocketAddr::V4(addr) if addr.ip().is_private() => Some(*addr.ip()),
        _ => None,
    }
}

async fn listen(host: Ipv4Addr, app: Router) -> Result<(), String> {
    let listener = TcpListener::bind((host, PORT))
        .await
        .map_err(|e| format!("{host}:{PORT}: {e}"))?;
    axum::serve(
        listener,
        app.into_make_service_with_connect_info::<SocketAddr>(),
    )
    .await
    .map_err(|e| e.to_string())
}

pub async fn serve(printer: Printer, key: String) -> Result<(), String> {
    let lan_ip = printer.lan_ip;
    let app = routes(printer, key);
    if cfg!(feature = "machine") {
        listen(Ipv4Addr::UNSPECIFIED, app).await
    } else if let Some(ip) = lan_ip {
        tokio::select! {
            result = listen(ip, app.clone()) => result,
            result = listen(Ipv4Addr::LOCALHOST, app) => result,
        }
    } else {
        listen(Ipv4Addr::LOCALHOST, app).await
    }
}

fn routes(printer: Printer, key: String) -> Router {
    let temps: TempHistory = Default::default();
    if let Ok(handle) = tokio::runtime::Handle::try_current() {
        let mut watch = printer.status.clone();
        let store = temps.clone();
        handle.spawn(async move {
            let mut ticker = tokio::time::interval(Duration::from_secs(2));
            ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
            loop {
                ticker.tick().await;
                let snap = watch.borrow_and_update().clone();
                if snap.status.connected {
                    let now = Instant::now();
                    let mut buf = store.lock().unwrap();
                    while buf
                        .front()
                        .is_some_and(|(at, _)| now.saturating_duration_since(*at) > TEMP_WINDOW)
                    {
                        buf.pop_front();
                    }
                    if buf.len() >= TEMP_CAPACITY {
                        buf.pop_front();
                    }
                    buf.push_back((now, snap.status.actual));
                }
            }
        });
    }
    let api = Api {
        printer,
        key: key.into(),
        sessions: Default::default(),
        pairing: Default::default(),
        start: Instant::now(),
        upload: Arc::new(Semaphore::new(1)),
        controls: Arc::new(Semaphore::new(1)),
        previews: Default::default(),
        sockets: Arc::new(Semaphore::new(SOCKET_LIMIT)),
        next_id: Arc::new(AtomicUsize::new(1)),
        temps,
    };
    let mut router = Router::new();
    for method in [
        "server.info",
        "printer.info",
        "server.files.roots",
        "printer.objects.list",
        "printer.gcode.help",
    ] {
        router =
            router.route(
                &format!("/{}", method.replace('.', "/")),
                get(move |State(api): State<Api>| async move {
                    Json(json!({"result":api.info(method)}))
                }),
            );
    }
    for method in [
        "printer.print.pause",
        "printer.print.resume",
        "printer.print.cancel",
    ] {
        router = router.route(
            &format!("/{}", method.replace('.', "/")),
            post(move |State(api): State<Api>| async move {
                api.control(method)
                    .await
                    .map(|result| Json(json!({"result":result})))
            }),
        );
    }
    router
        .route("/printer/gcode/script", post(scripts::post))
        .route(
            "/printer/emergency_stop",
            post(async || scripts::emergency()),
        )
        .route("/printer/controls", post(controls::apply))
        .route("/printer/mesh", get(controls::mesh))
        .route("/server/temperature_store", get(temperature_store))
        .route("/access/api_key", get(pairing::api_key))
        .route("/api/version", get(octoprint_version))
        .route("/printer/objects/query", get(query).post(query_json))
        .layer(DefaultBodyLimit::max(REQUEST_LIMIT))
        .merge(files::routes())
        .merge(history::routes())
        .merge(system::routes())
        .route_layer(middleware::from_fn_with_state(api.clone(), authenticate))
        .route("/websocket", get(socket::upgrade))
        .merge(dashboard::routes())
        .merge(pairing::public_routes())
        .layer(middleware::from_fn(check_origin))
        .with_state(api)
}

async fn temperature_store(State(api): State<Api>) -> Json<Value> {
    let now = Instant::now();
    let samples: Vec<Value> = api
        .temps
        .lock()
        .unwrap()
        .iter()
        .filter(|(at, _)| now.saturating_duration_since(*at) <= TEMP_WINDOW)
        .map(|(at, values)| {
            json!({
                "age_ms": now.saturating_duration_since(*at).as_millis() as u64,
                "values": values,
            })
        })
        .collect();
    Json(json!({"result": {"samples": samples}}))
}

// Snapmaker Orca checks the OctoPrint prefix before offering a local upload.
async fn octoprint_version() -> Json<Value> {
    Json(json!({
        "api": "0.1",
        "server": env!("CARGO_PKG_VERSION"),
        "text": "OctoPrint compatible (Artifex Panel)"
    }))
}

async fn check_origin(req: Request, next: Next) -> Result<Response, ApiError> {
    let headers = req.headers();
    if let Some(origin) = headers.get(header::ORIGIN) {
        let host = headers.get(header::HOST).and_then(|v| v.to_str().ok());
        if host.is_none_or(|host| {
            !origin
                .as_bytes()
                .eq_ignore_ascii_case(format!("http://{host}").as_bytes())
        }) || headers.get_all(header::HOST).iter().count() != 1
            || headers.get_all(header::ORIGIN).iter().count() != 1
        {
            return Err(ApiError::new(
                StatusCode::FORBIDDEN,
                "Cross-origin requests are disabled",
            ));
        }
    }
    let mut response = next.run(req).await;
    // The dashboard has stable resource names across APK updates. Printer
    // metadata and pictures also must not persist in shared browser caches.
    let headers = response.headers_mut();
    headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    headers.insert(
        header::X_CONTENT_TYPE_OPTIONS,
        HeaderValue::from_static("nosniff"),
    );
    headers.insert(
        "cross-origin-resource-policy",
        HeaderValue::from_static("same-origin"),
    );
    Ok(response)
}

async fn authenticate(
    State(api): State<Api>,
    req: Request,
    next: Next,
) -> Result<Response, ApiError> {
    if !api.authenticated(req.headers()) {
        return Err(ApiError::new(StatusCode::UNAUTHORIZED, "API key required"));
    }
    timeout(Duration::from_secs(600), next.run(req))
        .await
        .map_err(|_| ApiError::new(StatusCode::REQUEST_TIMEOUT, "Request timed out"))
}

async fn query(
    State(api): State<Api>,
    Query(fields): Query<HashMap<String, String>>,
) -> Result<Json<Value>, ApiError> {
    let objects = fields
        .into_iter()
        .map(|(name, fields)| {
            let names = (!fields.is_empty())
                .then(|| fields.split(',').map(str::to_owned).collect::<Vec<_>>());
            (name, names)
        })
        .collect();
    Ok(Json(json!({"result":api.query(&objects)})))
}

async fn query_json(
    State(api): State<Api>,
    Json(params): Json<Value>,
) -> Result<Json<Value>, ApiError> {
    Ok(Json(
        json!({"result":api.query(&objects::selection(&params)?)}),
    ))
}

impl Api {
    fn authenticated(&self, headers: &HeaderMap) -> bool {
        // Orca may inject its saved key alongside an explicit dashboard login.
        // Never fall through to that key if the supplied credential is wrong.
        if let Some(auth) = headers.get(header::AUTHORIZATION) {
            return auth
                .as_bytes()
                .strip_prefix(b"Bearer ")
                .is_some_and(|token| {
                    self.valid_key(token) || self.sessions.lock().unwrap().accept(token)
                });
        }
        headers
            .get("x-api-key")
            .is_some_and(|v| self.valid_key(v.as_bytes()))
    }

    fn valid_key(&self, bytes: &[u8]) -> bool {
        !self.key.is_empty() && self.key.as_bytes().ct_eq(bytes).into()
    }

    async fn request(&self, action: Action) -> Result<(), ApiError> {
        let (seconds, message) = if matches!(action, Action::Start { .. }) {
            (
                120,
                "Print start unconfirmed. Check the panel before retrying.",
            )
        } else if matches!(action, Action::Control { .. }) {
            (150, "Action unconfirmed. Check the panel before retrying.")
        } else {
            (15, "Printer did not respond")
        };
        timeout(Duration::from_secs(seconds), self.printer.request(action))
            .await
            .map_err(|_| ApiError::new(StatusCode::GATEWAY_TIMEOUT, message))?
            .map_err(|e| ApiError::new(StatusCode::CONFLICT, e))
    }

    async fn control(&self, method: &str) -> Result<Value, ApiError> {
        self.request(match method {
            "printer.print.pause" => Action::Pause,
            "printer.print.resume" => Action::Resume,
            "printer.print.cancel" => Action::Cancel,
            _ => unreachable!(),
        })
        .await?;
        Ok(json!("ok"))
    }

    fn info(&self, method: &str) -> Value {
        let snapshot = self.printer.status.borrow();
        let s = &snapshot.status;
        let (state, message) = objects::connection(s);
        match method {
            "server.info" => json!({
                "klippy_connected":s.connected,"klippy_state":state,"components":["file_manager"],
                "failed_components":[],"registered_directories":["gcodes"],"warnings":[],
                "websocket_count":SOCKET_LIMIT-self.sockets.available_permits(),
                "moonraker_version":concat!("artifex-panel-", env!("CARGO_PKG_VERSION")),
                "api_version":[1,4,0],"api_version_string":"1.4.0"
            }),
            "printer.info" => {
                json!({"state":state,"state_message":message,"hostname":snapshot.name,
                "software_version":s.firmware.as_deref().unwrap_or_default(),"cpu_info":std::env::consts::ARCH})
            }
            "server.files.roots" => json!([{"name":"gcodes","path":"gcodes","permissions":"rw"}]),
            "printer.gcode.help" => scripts::help(),
            "printer.objects.list" => json!({"objects":objects::NAMES}),
            _ => unreachable!(),
        }
    }

    fn query(&self, selection: &objects::Selection) -> Value {
        // Release the watch lock before host telemetry can touch the OS.
        let snapshot = self.printer.status.borrow().clone();
        let status = objects::read(&snapshot, selection);
        json!({"status":status, "eventtime":self.start.elapsed().as_secs_f64()})
    }
}
