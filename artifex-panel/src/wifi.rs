//! Settings owns the selected network, Android owns saved credentials.
use crate::app::{Modal, OskField, State};
use rune::Tx;
#[cfg(any(not(feature = "machine"), target_os = "android"))]
use std::time::{Duration, Instant};

#[derive(Clone, PartialEq, Eq)]
#[cfg_attr(feature = "machine", derive(serde::Deserialize, serde::Serialize))]
pub struct Network {
    pub ssid: String,
    pub security: String,
    pub id: i32,
    pub bars: u8,
}

impl Network {
    pub fn personal(&self) -> bool {
        matches!(self.security.as_str(), "WPA2" | "WPA")
    }
    pub fn supported(&self) -> bool {
        self.id >= 0 || self.personal() || self.security == "Open"
    }
}

#[derive(Default, PartialEq, Eq)]
#[cfg_attr(feature = "machine", derive(serde::Deserialize), serde(default))]
pub struct Snapshot {
    pub enabled: bool,
    pub switching: bool,
    pub scanning: bool,
    pub joining: bool,
    pub connected: Option<Network>,
    pub ip: String,
    pub networks: Vec<Network>,
    pub error: String,
}

#[cfg_attr(
    feature = "machine",
    derive(serde::Serialize),
    serde(tag = "action", rename_all = "lowercase")
)]
pub enum Request<'a> {
    Toggle {
        enabled: bool,
    },
    Scan,
    Connect {
        #[cfg_attr(feature = "machine", serde(flatten))]
        network: &'a Network,
        password: &'a str,
    },
    Forget {
        #[cfg_attr(feature = "machine", serde(flatten))]
        network: &'a Network,
    },
    #[cfg(all(feature = "machine", target_os = "android"))]
    Status,
    #[cfg(all(feature = "machine", target_os = "android"))]
    Close,
}

#[derive(Default)]
pub struct Wifi {
    pub status: Snapshot,
    pub selected: Option<Network>,
    #[cfg(all(feature = "machine", target_os = "android"))]
    pub app: Option<android_activity::AndroidApp>,
    #[cfg(all(feature = "machine", target_os = "android"))]
    visible: Option<usize>,
    #[cfg(all(feature = "machine", target_os = "android"))]
    remote_watching: bool,
    #[cfg(any(not(feature = "machine"), target_os = "android"))]
    pub(crate) next: Option<Instant>,
    #[cfg(not(feature = "machine"))]
    simulation: Option<Result<Network, ()>>,
}

impl Wifi {
    pub fn summary(&self) -> &str {
        let st = &self.status;
        if st.switching {
            "Switching…"
        } else if !st.enabled {
            "Off"
        } else {
            st.connected
                .as_ref()
                .map_or("Disconnected", |n| n.ssid.as_str())
        }
    }

    pub fn connected(&self, ap: &Network) -> bool {
        self.status
            .connected
            .as_ref()
            .is_some_and(|n| n.id == ap.id && n.ssid == ap.ssid)
    }

    pub fn request(&mut self, req: Request<'_>) {
        self.status.error.clear();
        match req {
            Request::Toggle { .. } => self.status.switching = true,
            Request::Scan => self.status.scanning = true,
            Request::Connect { .. } => self.status.joining = true,
            _ => {}
        }
        #[cfg(all(feature = "machine", target_os = "android"))]
        {
            self.exchange(Some(req));
            self.next = Some(Instant::now() + Duration::from_millis(100));
        }
        #[cfg(not(feature = "machine"))]
        self.simulate(req);
        #[cfg(all(feature = "machine", not(target_os = "android")))]
        {
            self.status = Snapshot {
                error: "Wi-Fi requires Artisan Android hardware.".into(),
                ..Default::default()
            };
        }
    }

    #[cfg(all(feature = "machine", target_os = "android"))]
    fn exchange(&mut self, req: Option<Request<'_>>) -> bool {
        let Some(app) = &self.app else { return false };
        match crate::gles::wifi_exchange(app, req) {
            Ok(Some(status)) if status != self.status => {
                self.status = status;
                true
            }
            Ok(_) => false,
            Err(()) => {
                self.status = Snapshot {
                    error: "Cannot access Android Wi-Fi.".into(),
                    ..Default::default()
                };
                true
            }
        }
    }

    #[cfg(all(feature = "machine", target_os = "android"))]
    fn tick(&mut self, visible: Option<usize>, remote: bool, tx: &mut Tx) -> bool {
        if visible != self.visible || (visible.is_none() && remote != self.remote_watching) {
            let was_active = self.visible.is_some() || self.remote_watching;
            self.visible = visible;
            self.remote_watching = visible.is_none() && remote;
            if visible.is_none() {
                self.status.joining = false;
                self.status.scanning = false;
                if !remote {
                    self.exchange(Some(Request::Close));
                    self.next = None;
                    return false;
                }
                if !was_active {
                    self.request(Request::Status);
                } else {
                    self.next = Some(Instant::now() + Duration::from_secs(15));
                }
            } else if visible == Some(1) {
                self.request(Request::Scan);
            } else if !was_active {
                self.request(Request::Status);
            }
        }
        let Some(next) = self.next else { return false };
        if let Some(wait) = next.checked_duration_since(Instant::now()) {
            tx.wake_after(wait);
            return false;
        }
        // Only read the cached Java result while Settings or remote access is active.
        let changed = self.exchange(None);
        let wait = if visible == Some(1) {
            Duration::from_millis(350)
        } else if visible.is_some() {
            Duration::from_millis(1500)
        } else {
            Duration::from_secs(15)
        };
        self.next = Some(Instant::now() + wait);
        tx.wake_after(wait);
        changed
    }

    #[cfg(not(feature = "machine"))]
    pub fn examples(&mut self) {
        let ap = |ssid: &str, security: &str, id, bars| Network {
            ssid: ssid.into(),
            security: security.into(),
            id,
            bars,
        };
        self.status = Snapshot {
            enabled: true,
            ip: "192.168.0.56".into(),
            connected: Some(ap("Workshop 5GHz", "WPA2", 0, 4)),
            networks: vec![
                ap("Studio Guest", "WPA2", -1, 4),
                ap("Lab-IoT", "Open", -1, 4),
                ap("FabLab-Bench-A", "WPA2", -1, 3),
                ap("FabLab-Bench-B", "WPA2", -1, 3),
                ap("Office-Main", "WPA2", 1, 3),
                ap("Garage-Mesh", "WPA2", -1, 1),
            ],
            ..Default::default()
        };
    }

    #[cfg(not(feature = "machine"))]
    fn simulate(&mut self, req: Request<'_>) {
        let st = &mut self.status;
        match req {
            Request::Toggle { enabled } => {
                st.enabled = enabled;
                st.switching = false;
                st.scanning = false;
            }
            Request::Scan => {}
            Request::Connect { network, password } => {
                self.simulation = Some(if password == "wrongpass" {
                    Err(())
                } else {
                    Ok(network.clone())
                });
            }
            Request::Forget { network } => {
                if st.connected.as_ref().is_some_and(|n| n.id == network.id) {
                    st.networks.insert(0, st.connected.take().unwrap());
                }
                for n in &mut st.networks {
                    if n.id == network.id {
                        n.id = -1;
                    }
                }
            }
        }
        self.next = Some(Instant::now() + Duration::from_millis(850));
    }

    #[cfg(not(feature = "machine"))]
    fn tick(&mut self, _: Option<usize>, _: bool, tx: &mut Tx) -> bool {
        let Some(at) = self.next else { return false };
        if let Some(wait) = at.checked_duration_since(Instant::now()) {
            tx.wake_after(wait);
            return false;
        }
        self.next = None;
        let st = &mut self.status;
        st.scanning = false;
        st.joining = false;
        match self.simulation.take() {
            Some(Ok(mut network)) => {
                if network.id < 0 {
                    network.id = st
                        .networks
                        .iter()
                        .chain(&st.connected)
                        .map(|n| n.id)
                        .max()
                        .unwrap_or(-1)
                        + 1;
                }
                st.networks.retain(|n| n.ssid != network.ssid);
                if let Some(old) = st.connected.replace(network) {
                    st.networks.insert(0, old);
                }
            }
            Some(Err(())) => st.error = "Authentication failed. Check the password.".into(),
            None => {}
        }
        true
    }
}

impl State {
    pub fn select_network(&mut self, network: Network) {
        let password = network.id < 0 && network.personal();
        self.wifi.selected = Some(network);
        self.wifi.status.error.clear();
        if password {
            self.wifi_password();
        } else {
            self.modal = Some(Modal::Wifi);
        }
    }

    pub fn wifi_password(&mut self) {
        if let Some(ap) = &self.wifi.selected {
            self.open_osk_secret(OskField::Wifi, format!("Password for {}", ap.ssid), "");
        }
    }

    pub fn connect_wifi(&mut self, password: &str) {
        if let Some(network) = self.wifi.selected.clone() {
            self.modal = Some(Modal::Wifi);
            self.wifi.request(Request::Connect {
                network: &network,
                password,
            });
        }
    }

    pub fn forget_wifi(&mut self) {
        if let Some(network) = self.wifi.selected.take() {
            self.wifi.request(Request::Forget { network: &network });
        }
        self.modal = None;
    }

    pub(crate) fn poll_wifi(&mut self, tx: &mut Tx) -> bool {
        #[cfg(all(feature = "machine", not(target_os = "android")))]
        {
            let _ = tx;
            false
        }
        #[cfg(any(not(feature = "machine"), target_os = "android"))]
        {
            let visible = (self.page == 4
                && self.status.phase == crate::machine::Phase::Idle
                && self.standby_seconds.is_none())
            .then_some(self.settings_cat);
            let joining = self.wifi.status.joining;
            let remote = self.remote_enabled && self.standby_seconds.is_none();
            #[cfg(feature = "machine")]
            let remote = remote || (self.startup_pending && self.status.startup_updates);
            let changed = self.wifi.tick(visible, remote, tx);
            if changed && joining && !self.wifi.status.joining && self.modal == Some(Modal::Wifi) {
                if self.wifi.status.error.is_empty() {
                    self.modal = None;
                } else if let Some(ap) = &mut self.wifi.selected {
                    // Android may already have saved the network before authentication failed.
                    ap.id = self
                        .wifi
                        .status
                        .networks
                        .iter()
                        .find(|n| n.ssid == ap.ssid && n.security == ap.security)
                        .map_or(-1, |n| n.id);
                }
            }
            changed
        }
    }
}
