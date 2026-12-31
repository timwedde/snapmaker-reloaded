package dev.snapmaker.artisanpanel.machine;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.ScanResult;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.text.format.Formatter;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

// Platform-signed Artisan Android 10 image. Only the worker touches WifiManager.
@SuppressWarnings("deprecation")
final class PanelWifi extends BroadcastReceiver {
    private final Context context;
    private final WifiManager radio;
    private final HandlerThread thread = new HandlerThread("PanelWifi");
    private final Handler worker;
    private final AtomicReference<String> latest = new AtomicReference<>();
    // A snapshot from before a queued connect must never acknowledge that connect.
    private final AtomicInteger queued = new AtomicInteger();
    private boolean watching, scanning;
    private int joining = -1;
    private String error = "";
    private final Runnable scanTimeout = () -> {
        scanning = false;
        error = "Scan timed out. Showing cached networks.";
        refresh();
    };
    private final Runnable joinTimeout = () -> failJoin("Connection timed out. Check the network and try again.");

    PanelWifi(Context context) {
        this.context = context.getApplicationContext();
        radio = context.getSystemService(WifiManager.class);
        thread.start();
        worker = new Handler(thread.getLooper());
    }

    // Called from the native render loop. Reading a snapshot never makes a binder call.
    String exchange(String command) {
        if (command == null) return queued.get() == 0 ? latest.getAndSet(null) : null;
        queued.incrementAndGet();
        worker.post(() -> {
            try { handle(command); }
            finally { queued.decrementAndGet(); }
        });
        return null;
    }

    private void handle(String command) {
        try {
            JSONObject request = new JSONObject(command);
            String action = request.getString("action");
            error = "";
            if (action.equals("close")) {
                stop();
                return;
            }
            if (!watching) {
                IntentFilter filter = new IntentFilter();
                filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
                filter.addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
                filter.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
                filter.addAction(WifiManager.SUPPLICANT_STATE_CHANGED_ACTION);
                context.registerReceiver(this, filter, null, worker);
                watching = true;
            }
            switch (action) {
                case "status": break;
                case "scan": scan(); break;
                case "toggle":
                    if (!radio.setWifiEnabled(request.getBoolean("enabled")))
                        error = "Android rejected the Wi-Fi change.";
                    break;
                case "connect": case "forget": change(request, action); break;
                default: throw new JSONException("Unknown Wi-Fi action");
            }
        } catch (JSONException | RuntimeException e) {
            error = "Android could not change Wi-Fi settings.";
        }
        refresh();
    }

    private void stop() {
        if (watching) context.unregisterReceiver(this);
        watching = scanning = false;
        joining = -1;
        worker.removeCallbacks(scanTimeout);
        worker.removeCallbacks(joinTimeout);
        latest.set(null);
    }

    void close() {
        worker.post(() -> { stop(); thread.quitSafely(); });
    }

    private void scan() {
        if (!radio.isWifiEnabled() || scanning) return;
        scanning = radio.startScan();
        if (scanning) worker.postDelayed(scanTimeout, 12000);
        else error = "Scan unavailable. Showing cached networks.";
    }

    @Override public void onReceive(Context c, Intent intent) {
        if (!watching) return;
        try {
            switch (intent.getAction()) {
                case WifiManager.SCAN_RESULTS_AVAILABLE_ACTION:
                    if (scanning && !intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false))
                        error = "Scan failed. Showing cached networks.";
                    scanning = false;
                    worker.removeCallbacks(scanTimeout);
                    break;
                case WifiManager.WIFI_STATE_CHANGED_ACTION:
                    if (!isInitialStickyBroadcast() && intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, -1)
                            == WifiManager.WIFI_STATE_ENABLED) scan();
                    break;
                case WifiManager.SUPPLICANT_STATE_CHANGED_ACTION:
                    if (joining < 0 || isInitialStickyBroadcast()) return;
                    if (intent.getIntExtra(WifiManager.EXTRA_SUPPLICANT_ERROR, -1)
                            == WifiManager.ERROR_AUTHENTICATING) {
                        failJoin("Authentication failed. Check the password.");
                        return;
                    }
                    break;
            }
        } catch (RuntimeException e) {
            error = "Wi-Fi status unavailable.";
        }
        refresh();
    }

    private void failJoin(String message) {
        joining = -1;
        worker.removeCallbacks(joinTimeout);
        error = message;
        refresh();
    }

    private static String quote(String text) {
        return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static String security(ScanResult ap) {
        String caps = ap.capabilities;
        if (caps.contains("WAPI") || caps.contains("DPP")) return "Unsupported";
        if (caps.contains("PSK")) return caps.contains("WPA2") || caps.contains("RSN") ? "WPA2" : "WPA";
        if (caps.contains("SAE")) return "WPA3";
        if (caps.contains("EAP")) return "Enterprise";
        if (caps.contains("WEP")) return "WEP";
        if (caps.contains("OWE") || caps.contains("RSN")
                || caps.contains("WPA")) return "Unsupported";
        return "Open";
    }

    private static WifiConfiguration saved(List<WifiConfiguration> configs, String name, String security) {
        int type;
        switch (security) {
            case "WPA": case "WPA2": type = WifiConfiguration.KeyMgmt.WPA_PSK; break;
            case "Open": type = WifiConfiguration.KeyMgmt.NONE; break;
            case "WPA3": type = WifiConfiguration.KeyMgmt.SAE; break;
            case "Enterprise": type = WifiConfiguration.KeyMgmt.WPA_EAP; break;
            default: return null;
        }
        for (WifiConfiguration config : configs) {
            if (quote(name).equals(config.SSID) && config.allowedKeyManagement.get(type)
                    && (type != WifiConfiguration.KeyMgmt.NONE || config.wepKeys[0] == null))
                return config;
        }
        return null;
    }

    private void change(JSONObject request, String action) throws JSONException {
        String name = request.getString("ssid");
        String security = request.getString("security");
        List<WifiConfiguration> configs = radio.getConfiguredNetworks();
        WifiConfiguration config = saved(configs, name, security);
        if (action.equals("forget") && security.equals("Saved")) {
            for (WifiConfiguration candidate : configs) {
                if (candidate.networkId == request.getInt("id") && quote(name).equals(candidate.SSID))
                    config = candidate;
            }
        }
        int id = config == null ? -1 : config.networkId;
        if (id != request.getInt("id")) {
            error = "Saved networks changed. Select the network again.";
            return;
        }
        if (action.equals("forget")) {
            if (id < 0 || !radio.removeNetwork(id)) error = "Could not forget network.";
            return;
        }
        String password = request.optString("password", "");
        if (id < 0 || !password.isEmpty()) {
            WifiConfiguration next = new WifiConfiguration();
            next.SSID = quote(name);
            if (security.equals("Open")) next.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
            else if ((security.equals("WPA2") || security.equals("WPA")) && password.length() >= 8) {
                next.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
                next.preSharedKey = quote(password);
            } else {
                error = "Unsupported network or invalid password.";
                return;
            }
            next.networkId = id;
            id = id < 0 ? radio.addNetwork(next) : radio.updateNetwork(next);
        }
        if (id < 0 || !radio.enableNetwork(id, true)) {
            error = "Android could not connect to this network.";
            return;
        }
        joining = id;
        worker.postDelayed(joinTimeout, 30000);
    }

    private void refresh() {
        if (!watching) {
            latest.set("{\"error\":\"Wi-Fi service unavailable.\"}");
            return;
        }
        try {
            JSONObject data = new JSONObject();
            int state = radio.getWifiState();
            boolean enabled = state == WifiManager.WIFI_STATE_ENABLED;
            if (!enabled) {
                worker.removeCallbacks(scanTimeout);
                scanning = false;
            }
            if (!enabled && joining >= 0) {
                joining = -1;
                worker.removeCallbacks(joinTimeout);
                error = "Wi-Fi turned off during connection.";
            }
            data.put("enabled", enabled);
            data.put("switching", state == WifiManager.WIFI_STATE_ENABLING || state == WifiManager.WIFI_STATE_DISABLING);
            JSONArray networks = new JSONArray();
            if (enabled) {
                WifiInfo info = radio.getConnectionInfo();
                int current = info.getSupplicantState() == SupplicantState.COMPLETED
                        && info.getIpAddress() != 0 ? info.getNetworkId() : -1;
                if (current >= 0 && current == joining) {
                    joining = -1;
                    worker.removeCallbacks(joinTimeout);
                }
                List<WifiConfiguration> configs = radio.getConfiguredNetworks();
                HashMap<String,ScanResult> strongest = new HashMap<>();
                for (ScanResult ap : radio.getScanResults()) {
                    if (ap.SSID.isEmpty()) continue;
                    String key = security(ap) + ":" + ap.SSID;
                    ScanResult old = strongest.get(key);
                    if (old == null || old.level < ap.level) strongest.put(key, ap);
                }
                ArrayList<ScanResult> sorted = new ArrayList<>(strongest.values());
                sorted.sort((a,b) -> a.level != b.level ? Integer.compare(b.level,a.level) : a.SSID.compareTo(b.SSID));
                JSONObject connected = null;
                for (ScanResult ap : sorted) {
                    String security = security(ap);
                    WifiConfiguration config = saved(configs, ap.SSID, security);
                    int id = config == null ? -1 : config.networkId;
                    JSONObject row = network(ap.SSID, security, id, ap.level);
                    if (current >= 0 && id == current) connected = row;
                    else networks.put(row);
                }
                if (current >= 0) {
                    if (connected == null) {
                        String ssid = info.getSSID();
                        if (ssid.startsWith("\"") && ssid.endsWith("\"") && ssid.length() >= 2)
                            ssid = ssid.substring(1, ssid.length()-1);
                        connected = network(ssid, "Saved", current, info.getRssi());
                    }
                    data.put("connected", connected);
                    data.put("ip", Formatter.formatIpAddress(info.getIpAddress()));
                }
            }
            data.put("networks", networks);
            data.put("scanning", enabled && scanning);
            data.put("joining", joining >= 0);
            data.put("error", error);
            latest.set(data.toString());
        } catch (JSONException | RuntimeException e) {
            latest.set("{\"error\":\"Wi-Fi unavailable. Check Android network permissions.\"}");
        }
    }

    private JSONObject network(String ssid, String security, int id, int level) throws JSONException {
        return new JSONObject().put("ssid", ssid).put("security", security).put("id", id)
                .put("bars", 1 + WifiManager.calculateSignalLevel(level, 4));
    }
}
