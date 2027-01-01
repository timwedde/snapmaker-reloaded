//! Approve-on-screen pairing for desktop browsers and one-click API key copy.
use super::{Api, ApiError};
use crate::service::Action;
use axum::{
    Json, Router,
    extract::{ConnectInfo, Query, State},
    http::{Extensions, HeaderMap, StatusCode, header},
    routing::post,
};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    net::SocketAddr,
    time::{Duration, Instant},
};
use subtle::ConstantTimeEq;
use tokio::time::timeout;

pub(super) const PAIR_TIMEOUT: Duration = Duration::from_secs(60);

#[derive(Clone, Copy, PartialEq, Eq)]
enum PairState {
    Pending,
    Approved,
    Declined,
}

struct Pending {
    id: String,
    created: Instant,
    state: PairState,
    task: Option<tokio::task::JoinHandle<()>>,
}

impl Pending {
    fn expired(&self) -> bool {
        self.created.elapsed() >= PAIR_TIMEOUT
    }

    fn matches(&self, id: &str) -> bool {
        self.id.len() == id.len() && bool::from(self.id.as_bytes().ct_eq(id.as_bytes()))
    }
}

#[derive(Default)]
pub(super) struct Pairing(Option<Pending>);

impl Pairing {
    fn prune(&mut self) {
        if self.0.as_ref().is_some_and(Pending::expired) {
            if let Some(mut old) = self.0.take()
                && let Some(task) = old.task.take()
            {
                task.abort();
            }
        }
    }
}

pub(super) fn public_routes() -> Router<Api> {
    Router::new()
        .route("/access/pair", post(start).get(poll))
        .route("/access/pair/cancel", post(cancel))
}

pub(super) async fn api_key(State(api): State<Api>) -> Json<Value> {
    Json(json!({ "result": { "api_key": api.key.as_ref() } }))
}

fn client_label(headers: &HeaderMap, peer: Option<SocketAddr>) -> String {
    let ua = headers
        .get(header::USER_AGENT)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    let browser = if ua.contains("Edg/") {
        "Edge"
    } else if ua.contains("Firefox/") {
        "Firefox"
    } else if ua.contains("Chrome/") || ua.contains("CriOS/") {
        "Chrome"
    } else if ua.contains("Safari/") {
        "Safari"
    } else {
        "Browser"
    };
    let os = if ua.contains("iPhone") || ua.contains("iPad") {
        "iOS"
    } else if ua.contains("Android") {
        "Android"
    } else if ua.contains("Mac OS X") || ua.contains("Macintosh") {
        "macOS"
    } else if ua.contains("Windows") {
        "Windows"
    } else if ua.contains("Linux") {
        "Linux"
    } else {
        ""
    };
    let agent = if os.is_empty() {
        browser.to_string()
    } else {
        format!("{browser} on {os}")
    };
    match peer {
        Some(addr) => format!("{agent} · {}", addr.ip()),
        None => agent,
    }
}

async fn start(
    State(api): State<Api>,
    extensions: Extensions,
    headers: HeaderMap,
) -> Result<Json<Value>, ApiError> {
    let peer = extensions
        .get::<ConnectInfo<SocketAddr>>()
        .map(|ConnectInfo(addr)| *addr);
    let mut rand_id = [0u8; 24];
    let mut rand_code = [0u8; 4];
    getrandom::fill(&mut rand_id)
        .and_then(|()| getrandom::fill(&mut rand_code))
        .map_err(|_| ApiError::new(StatusCode::SERVICE_UNAVAILABLE, "Pairing unavailable"))?;
    let id = hex::encode(rand_id);
    let num = u32::from_le_bytes(rand_code) % 1_000_000;
    let code = format!("{:03} {:03}", num / 1000, num % 1000);
    let client = client_label(&headers, peer);

    {
        let mut guard = api.pairing.lock().unwrap();
        guard.prune();
        if let Some(current) = &guard.0
            && current.state == PairState::Pending
        {
            return Err(ApiError::new(
                StatusCode::CONFLICT,
                "Another pairing request is already waiting on the printer.",
            ));
        }
        let api_bg = api.clone();
        let id_bg = id.clone();
        let code_bg = code.clone();
        let task = tokio::spawn(async move {
            let outcome = timeout(
                PAIR_TIMEOUT,
                api_bg.printer.request(Action::Pair {
                    code: code_bg,
                    client,
                }),
            )
            .await;
            let next_state = match outcome {
                Ok(Ok(())) => PairState::Approved,
                _ => PairState::Declined,
            };
            let mut guard = api_bg.pairing.lock().unwrap();
            if let Some(pending) = &mut guard.0
                && pending.matches(&id_bg)
                && pending.state == PairState::Pending
            {
                pending.state = next_state;
                pending.task = None;
            }
        });
        guard.0 = Some(Pending {
            id: id.clone(),
            created: Instant::now(),
            state: PairState::Pending,
            task: Some(task),
        });
    }

    Ok(Json(json!({
        "id": id,
        "code": code,
        "expires_in": PAIR_TIMEOUT.as_secs(),
    })))
}

#[derive(Deserialize)]
struct PollQuery {
    id: String,
}

async fn poll(State(api): State<Api>, Query(q): Query<PollQuery>) -> Json<Value> {
    let mut guard = api.pairing.lock().unwrap();
    guard.prune();
    let Some(pending) = &guard.0 else {
        return Json(json!({ "status": "expired" }));
    };
    if !pending.matches(&q.id) {
        return Json(json!({ "status": "expired" }));
    }
    match pending.state {
        PairState::Pending => Json(json!({ "status": "pending" })),
        PairState::Approved => {
            guard.0 = None;
            Json(json!({ "status": "approved", "api_key": api.key.as_ref() }))
        }
        PairState::Declined => {
            guard.0 = None;
            Json(json!({ "status": "declined" }))
        }
    }
}

#[derive(Deserialize)]
struct CancelBody {
    id: String,
}

async fn cancel(State(api): State<Api>, Json(body): Json<CancelBody>) -> Json<Value> {
    let mut guard = api.pairing.lock().unwrap();
    if guard.0.as_ref().is_some_and(|p| p.matches(&body.id))
        && let Some(mut old) = guard.0.take()
        && let Some(task) = old.task.take()
    {
        task.abort();
    }
    Json(json!({ "ok": true }))
}
