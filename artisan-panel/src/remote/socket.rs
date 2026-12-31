use super::{Api, ApiError, REQUEST_LIMIT, files, objects};
use axum::{
    extract::{
        State,
        ws::{Message, WebSocket, WebSocketUpgrade},
    },
    http::{HeaderMap, StatusCode},
    response::Response,
};
use serde_json::{Value, json};
use std::sync::atomic::Ordering;
use tokio::time::{Duration, sleep, timeout};

pub async fn upgrade(
    State(api): State<Api>,
    headers: HeaderMap,
    ws: WebSocketUpgrade,
) -> Result<Response, ApiError> {
    // Browser sessions identify in-band so their idle timeout also applies to the socket.
    let authenticated = headers
        .get("x-api-key")
        .is_some_and(|key| api.valid_key(key.as_bytes()));
    if !authenticated && headers.contains_key("x-api-key") {
        return Err(ApiError::new(StatusCode::UNAUTHORIZED, "Invalid API key"));
    }
    let permit = api
        .sockets
        .clone()
        .try_acquire_owned()
        .map_err(|_| ApiError::new(StatusCode::SERVICE_UNAVAILABLE, "Too many connections"))?;
    let session = Session {
        id: api.next_id.fetch_add(1, Ordering::Relaxed),
        authenticated,
        dashboard_token: None,
        holding: false,
        selection: objects::Selection::new(),
        previous: Value::Null,
    };
    Ok(ws
        .max_message_size(REQUEST_LIMIT)
        .max_frame_size(REQUEST_LIMIT)
        .on_upgrade(move |socket| async move {
            let _slot = permit;
            session.run(socket, api).await;
        }))
}

struct Session {
    id: usize,
    authenticated: bool,
    dashboard_token: Option<String>,
    holding: bool,
    selection: objects::Selection,
    previous: Value,
}

impl Session {
    async fn run(mut self, mut socket: WebSocket, api: Api) {
        let mut status = api.printer.status.clone();
        let deadline = sleep(Duration::from_secs(10));
        tokio::pin!(deadline);
        let mut stats = tokio::time::interval(Duration::from_secs(5));
        stats.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        loop {
            let response = tokio::select! {
                _ = &mut deadline, if !self.authenticated || self.dashboard_token.is_some() => break,
                frame = socket.recv() => match frame {
                    Some(Ok(Message::Text(text))) => {
                        let response = self.handle(&api,&text).await;
                        if self.dashboard_token.is_some() {
                            deadline.as_mut().reset(tokio::time::Instant::now() + super::dashboard::SESSION_IDLE);
                        }
                        response
                    },
                    Some(Ok(Message::Ping(_)|Message::Pong(_))) => continue,
                    _ => break,
                },
                _ = stats.tick(), if self.selection.contains_key("system_stats") => {
                    status.mark_changed();
                    continue;
                }
                changed = status.changed(), if !self.selection.is_empty() => {
                    if changed.is_err() { break; }
                    let snapshot = status.borrow_and_update().clone();
                    let next = objects::read(&snapshot, &self.selection);
                    objects::delta(&mut self.previous,next).map(|delta| json!({
                        "jsonrpc":"2.0","method":"notify_status_update",
                        "params":[delta, api.start.elapsed().as_secs_f64()]
                    }))
                }
            };
            if let Some(response) = response {
                let sent = timeout(
                    Duration::from_secs(10),
                    socket.send(Message::Text(response.to_string().into())),
                )
                .await;
                if !matches!(sent, Ok(Ok(()))) {
                    break;
                }
            }
        }
        if self.holding {
            let _ = api
                .printer
                .request(crate::service::Action::HoldJog {
                    mask: 0,
                    percent: 0,
                })
                .await;
        }
    }

    async fn handle(&mut self, api: &Api, text: &str) -> Option<Value> {
        let Ok(call) = serde_json::from_str::<Value>(text) else {
            return Some(error(Value::Null, -32700, "Parse error"));
        };
        let id = call["id"].clone();
        if call["jsonrpc"] != "2.0"
            || !call["method"].is_string()
            || !(id.is_null() || id.is_string() || id.is_number())
        {
            return Some(error(Value::Null, -32600, "Invalid request"));
        }
        let params = &call["params"];
        if !params.is_null() && !params.is_object() {
            return call
                .get("id")
                .map(|_| error(id, -32602, "Expected named parameters"));
        }
        let method = call["method"].as_str().unwrap();
        let result = self.dispatch(api, method, params).await;
        call.get("id")?;
        Some(match result {
            Ok(value) => json!({"jsonrpc":"2.0","id":id,"result":value}),
            Err(err) => {
                let code = match err.status {
                    StatusCode::NOT_IMPLEMENTED => -32601,
                    StatusCode::BAD_REQUEST => -32602,
                    other => other.as_u16() as i32,
                };
                error(id, code, &err.message)
            }
        })
    }

    async fn dispatch(
        &mut self,
        api: &Api,
        method: &str,
        params: &Value,
    ) -> Result<Value, ApiError> {
        if let Some(token) = &self.dashboard_token {
            self.authenticated = api.sessions.lock().unwrap().accept(token.as_bytes());
        } else if !self.authenticated && method == "server.connection.identify" {
            if let Some(token) = params["access_token"].as_str() {
                if api.sessions.lock().unwrap().accept(token.as_bytes()) {
                    self.dashboard_token = Some(token.into());
                    self.authenticated = true;
                }
            } else if let Some(key) = params["api_key"].as_str() {
                self.authenticated = api.valid_key(key.as_bytes());
            }
        }
        if !self.authenticated {
            return Err(ApiError::new(StatusCode::UNAUTHORIZED, "API key required"));
        }
        Ok(match method {
            "server.connection.identify" => json!({"connection_id":self.id}),
            "server.websocket.id" => json!({"websocket_id":self.id}),
            "server.info" | "printer.info" | "server.files.roots" | "printer.objects.list" => {
                api.info(method)
            }
            "printer.objects.query" => api.query(&objects::selection(params)?),
            "printer.objects.subscribe" => {
                self.selection = objects::selection(params)?;
                let response = api.query(&self.selection);
                self.previous = response["status"].clone();
                response
            }
            "printer.print.pause" | "printer.print.resume" | "printer.print.cancel" => {
                api.control(method).await?
            }
            "artisan.hold_jog" => {
                let mask = params["mask"]
                    .as_u64()
                    .and_then(|v| u8::try_from(v).ok())
                    .ok_or_else(|| ApiError::bad_request("Invalid mask"))?;
                let percent = params["percent"]
                    .as_u64()
                    .and_then(|v| u16::try_from(v).ok())
                    .unwrap_or(0);
                self.holding = mask != 0;
                api.printer
                    .request(crate::service::Action::HoldJog { mask, percent })
                    .await
                    .map_err(|message| ApiError::new(StatusCode::CONFLICT, message))?;
                json!("ok")
            }
            "server.history.totals" => super::history::totals(api).await?,
            "machine.system_info" => super::system::info(),
            "printer.gcode.help" => super::scripts::help(),
            "printer.emergency_stop" => return Err(super::scripts::emergency()),
            "printer.gcode.script" => {
                let args = serde_json::from_value(params.clone())
                    .map_err(|_| ApiError::bad_request("Expected a single script parameter"))?;
                super::scripts::run(api, args).await?
            }
            "server.history.list" => super::history::rpc(api, params).await?,
            "printer.print.start"
            | "server.files.move"
            | "server.files.delete_file"
            | "server.files.list"
            | "server.files.get_directory"
            | "server.files.metadata" => files::rpc(api, method, params).await?,
            _ => {
                return Err(ApiError::new(
                    StatusCode::NOT_IMPLEMENTED,
                    "Method not found",
                ));
            }
        })
    }
}

fn error(id: Value, code: i32, message: &str) -> Value {
    json!({"jsonrpc":"2.0","id":id,"error":{"code":code,"message":message}})
}
