package dev.snapmaker.artisanpanel.machine;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlarmManager;
import android.app.AlertDialog;
import android.app.NativeActivity;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.SoundPool;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Bundle;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.lang.reflect.Method;

/** Keep the native UART worker behind the foreground handover. */
public final class LaunchActivity extends Activity {
    private static final String STOCK = "com.snapmaker.fabscreena400";
    private static final String RELOADED = "dev.snapmaker.reloaded";

    // Both activities run on the main thread in the same process.
    public static final class Panel extends NativeActivity {
        public Object updateService() { return new PanelUpdates(getApplicationContext()); }

        private static Panel current;
        private boolean dark;
        private PanelWifi wifi;
        private PanelCamera camera;
        private ConnectivityManager.NetworkCallback tzCallback;
        private final AtomicBoolean tzFetching = new AtomicBoolean(false);
        private volatile long tzLastNetwork = -1L;
        private SoundPool soundPool;
        private AudioTrack audioKeepAlive;
        private final int[] soundIds = new int[14];

        private final ArrayList<NsdManager.RegistrationListener> registrations = new ArrayList<>();

        public void advertise(String name, String version, int port) {
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                stopDiscovery();
                if (name.isEmpty()) return;
                NsdManager nsd = getSystemService(NsdManager.class);
                if (nsd == null) return;
                for (String type : new String[]{"_snapmaker._tcp", "_octoprint._tcp", "_moonraker._tcp"}) {
                    NsdServiceInfo info = new NsdServiceInfo();
                    info.setServiceName(name);
                    info.setServiceType(type);
                    info.setPort(port);
                    info.setAttribute("version", version);
                    info.setAttribute("model", "Artisan A400");
                    var listener = new NsdManager.RegistrationListener() {
                        public void onServiceRegistered(NsdServiceInfo service) {}
                        public void onServiceUnregistered(NsdServiceInfo service) {}
                        public void onRegistrationFailed(NsdServiceInfo service, int code) {
                            android.util.Log.w("ArtifexPanel", "Could not register " + type + ": " + code);
                            runOnUiThread(() -> registrations.remove(this));
                        }
                        public void onUnregistrationFailed(NsdServiceInfo service, int code) {
                            android.util.Log.w("ArtifexPanel", "Could not withdraw " + type + ": " + code);
                        }
                    };
                    try {
                        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener);
                        registrations.add(listener);
                    } catch (RuntimeException e) {
                        android.util.Log.w("ArtifexPanel", "Discovery unavailable", e);
                    }
                }
            });
        }

        private void stopDiscovery() {
            NsdManager nsd = getSystemService(NsdManager.class);
            for (var listener : registrations) {
                try {
                    nsd.unregisterService(listener);
                } catch (RuntimeException e) {
                    android.util.Log.w("ArtifexPanel", "Could not withdraw discovery", e);
                }
            }
            registrations.clear();
        }

        public synchronized String wifi(String command) {
            if (wifi == null) wifi = new PanelWifi(this);
            return wifi.exchange(command);
        }

        private PanelCamera cam() {
            if (camera == null) camera = new PanelCamera(this);
            return camera;
        }

        public synchronized String cameraInfo() {
            return cam().info();
        }

        public synchronized int cameraOpen() {
            return cam().open();
        }

        public synchronized byte[] cameraDescriptors() {
            return cam().descriptors();
        }

        public synchronized void cameraClose() {
            if (camera != null) camera.closeStream();
        }

        public java.nio.ByteBuffer decodeJpeg(byte[] jpeg, int srcW, int srcH, int maxDim) {
            PanelCamera c;
            synchronized (this) {
                c = cam();
            }
            return c.decodeJpeg(jpeg, srcW, srcH, maxDim);
        }

        // Android sleep also suspends the Goodix touch sensor. Only blank the LCD
        // backlight, leaving the foreground activity able to consume the wake tap.
        public synchronized boolean setStandbyLight(boolean blank) {
            if (blank == dark) return true;
            try {
                var loader = new dalvik.system.PathClassLoader(
                    "/system/framework/android.hardware.light-V2.0-java.jar", getClassLoader());
                Class<?> lights = loader.loadClass("android.hardware.light.V2_0.ILight");
                Class<?> state = loader.loadClass("android.hardware.light.V2_0.LightState");
                Object service = lights.getMethod("getService").invoke(null);
                Object value = state.getConstructor().newInstance();
                int brightness = blank ? 0 : android.provider.Settings.System.getInt(
                    getContentResolver(), android.provider.Settings.System.SCREEN_BRIGHTNESS, 60);
                if (!blank) brightness = Math.max(10, Math.min(255, brightness));
                state.getField("color").setInt(value, 0xff000000 | brightness * 0x010101);
                int result = (Integer) lights.getMethod("setLight", int.class, state)
                    .invoke(service, 0, value);
                if (result != 0) throw new IllegalStateException("Light service returned " + result);
                dark = blank;
                setAudioKeepAlive(!blank);
                android.util.Log.i("ArtifexPanel", "Standby backlight " + brightness);
                return true;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                android.util.Log.e("ArtifexPanel", "Backlight control failed", e);
                return false;
            }
        }

        @Override protected void onResume() {
            super.onResume();
            if (!dark) setAudioKeepAlive(true);
        }

        @Override protected void onPause() {
            setStandbyLight(false);
            setAudioKeepAlive(false);
            super.onPause();
        }


        private void startTimezoneSync() {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            if (cm == null) return;
            NetworkRequest req = new NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build();
            tzCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    long handle = network.getNetworkHandle();
                    if (handle == tzLastNetwork) return;
                    if (!tzFetching.compareAndSet(false, true)) return;
                    new Thread(() -> {
                        try {
                            String tz = fetchTimezone();
                            if (tz != null) {
                                tzLastNetwork = handle;
                                if (!tz.equals(TimeZone.getDefault().getID())) {
                                    AlarmManager am = getSystemService(AlarmManager.class);
                                    if (am != null) {
                                        am.setTimeZone(tz);
                                        android.util.Log.i("ArtifexPanel", "Auto-synced timezone: " + tz);
                                    }
                                }
                            }
                        } catch (RuntimeException e) {
                            android.util.Log.w("ArtifexPanel", "Timezone sync failed", e);
                        } finally {
                            tzFetching.set(false);
                        }
                    }, "tz-sync").start();
                }
            };
            try {
                cm.registerNetworkCallback(req, tzCallback);
            } catch (RuntimeException e) {
                tzCallback = null;
                android.util.Log.w("ArtifexPanel", "Could not watch network for timezone sync", e);
            }
        }

        private synchronized void stopTimezoneSync() {
            if (tzCallback == null) return;
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            if (cm != null) {
                try {
                    cm.unregisterNetworkCallback(tzCallback);
                } catch (RuntimeException ignored) {}
            }
            tzCallback = null;
        }

        private static String fetchTimezone() {
            HashSet<String> valid = new HashSet<>(Arrays.asList(TimeZone.getAvailableIDs()));
            for (String endpoint : new String[]{
                "https://ipapi.co/timezone/",
                "https://ipinfo.io/timezone",
            }) {
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection) new URL(endpoint).openConnection();
                    conn.setConnectTimeout(5000);
                    conn.setReadTimeout(5000);
                    conn.setRequestProperty("User-Agent", "ArtifexPanel");
                    if (conn.getResponseCode() != 200) continue;
                    try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8)
                    )) {
                        String line = reader.readLine();
                        if (line != null) {
                            String tz = line.trim();
                            if (valid.contains(tz)) return tz;
                        }
                    }
                } catch (Exception e) {
                    android.util.Log.w("ArtifexPanel", "Timezone probe failed: " + endpoint, e);
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
            return null;
        }

        private void initSounds() {
            int[] rawIds = new int[]{
                R.raw.snd_tap,
                R.raw.snd_tick,
                R.raw.snd_toggle_on,
                R.raw.snd_toggle_off,
                R.raw.snd_hold_confirm,
                R.raw.snd_print_start,
                R.raw.snd_print_complete,
                R.raw.snd_print_paused,
                R.raw.snd_print_stopped,
                R.raw.snd_calibration_done,
                R.raw.snd_slicer_upload,
                R.raw.snd_pair_request,
                R.raw.snd_remote_action,
                R.raw.snd_fault,
            };
            try {
                AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();
                soundPool = new SoundPool.Builder()
                    .setMaxStreams(4)
                    .setAudioAttributes(attrs)
                    .build();
                for (int i = 0; i < rawIds.length; i++) {
                    soundIds[i] = soundPool.load(this, rawIds[i], 1);
                }
                initAudioKeepAlive(attrs);
            } catch (RuntimeException e) {
                android.util.Log.w("ArtifexPanel", "SoundPool init failed", e);
                soundPool = null;
            }
        }

        // Keep Android's AudioFlinger output and speaker amplifier awake while the
        // panel is active so short UI clicks do not get clipped by HAL standby wake-up.
        private void initAudioKeepAlive(AudioAttributes attrs) {
            try {
                int frames = 4800; // 200 ms of silent 24 kHz mono 16-bit PCM
                byte[] silence = new byte[frames * 2];
                AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(24000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build();
                AudioTrack track = new AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(fmt)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(silence.length)
                    .build();
                if (track.getState() == AudioTrack.STATE_INITIALIZED) {
                    track.write(silence, 0, silence.length);
                    track.setLoopPoints(0, frames, -1);
                    audioKeepAlive = track;
                } else {
                    track.release();
                }
            } catch (RuntimeException e) {
                android.util.Log.w("ArtifexPanel", "Audio keep-alive init failed", e);
            }
        }

        private synchronized void setAudioKeepAlive(boolean active) {
            AudioTrack track = audioKeepAlive;
            if (track == null) return;
            try {
                if (active) {
                    if (track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                        track.play();
                    }
                } else if (track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause();
                }
            } catch (RuntimeException e) {
                android.util.Log.w("ArtifexPanel", "Audio keep-alive toggle failed", e);
            }
        }

        public void playSound(int index, float volume) {
            SoundPool pool = soundPool;
            if (pool == null || index < 0 || index >= soundIds.length) return;
            int id = soundIds[index];
            if (id == 0) return;
            float v = Math.max(0.0f, Math.min(1.0f, volume));
            if (v <= 0.0f) return;
            pool.play(id, v, v, 1, 0, 1.0f);
        }

        @Override protected void onCreate(Bundle state) {
            super.onCreate(state);
            current = this;
            initSounds();
            startTimezoneSync();
        }

        @Override protected void onDestroy() {
            if (current == this) current = null;
            if (audioKeepAlive != null) {
                setAudioKeepAlive(false);
                audioKeepAlive.release();
                audioKeepAlive = null;
            }
            if (soundPool != null) {
                soundPool.release();
                soundPool = null;
            }
            stopTimezoneSync();
            stopDiscovery();
            if (wifi != null) wifi.close();
            if (camera != null) camera.close();
            super.onDestroy();
        }
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (Panel.current != null && !Panel.current.isFinishing()) {
            showPanel();
        } else if (controllerInUse()) {
            new AlertDialog.Builder(this)
                .setTitle("Take over printer controls?")
                .setMessage("This closes the other printer app. Continue only if the printer is idle and no update is running.")
                .setNegativeButton("Go back", (dialog, which) -> finish())
                .setPositiveButton("Printer is idle", (dialog, which) -> launch())
                .setOnCancelListener(dialog -> finish())
                .show();
        } else {
            launch();
        }
    }

    private boolean controllerInUse() {
        // Artifex claims the UART with TIOCEXCL. Stock may not use exclusive mode.
        ActivityManager manager = getSystemService(ActivityManager.class);
        var processes = manager.getRunningAppProcesses();
        if (processes != null) {
            for (var process : processes) {
                if (STOCK.equals(process.processName) || RELOADED.equals(process.processName)) return true;
            }
        }
        try {
            Os.close(Os.open("/dev/ttyMSM2", OsConstants.O_RDONLY | OsConstants.O_NOCTTY | OsConstants.O_NONBLOCK, 0));
            return false;
        } catch (ErrnoException e) {
            return e.errno != OsConstants.ENOENT;
        }
    }

    private void showPanel() {
        startActivity(new Intent(this, Panel.class));
        finish();
    }

    private void launch() {
        try {
            ActivityManager manager = getSystemService(ActivityManager.class);
            Method stop = ActivityManager.class.getMethod("forceStopPackage", String.class);
            stop.invoke(manager, STOCK);
            stop.invoke(manager, RELOADED);
            showPanel();
        } catch (ReflectiveOperationException | RuntimeException e) {
            android.util.Log.e("ArtifexPanel", "Handover failed", e);
            new AlertDialog.Builder(this).setMessage("Unable to take over printer controls.")
                .setPositiveButton("Close", (dialog, which) -> finish())
                .setOnCancelListener(dialog -> finish()).show();
        }
    }
}
