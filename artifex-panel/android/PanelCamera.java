package dev.snapmaker.artisanpanel.machine;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.util.Log;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;

// Platform-signed USB UVC bridge. Uses sysfs for accurate UVC discovery (Android 10's
// UsbDescriptorParser can mis-parse composite UVC+UAC descriptors) and UsbManager to
// open /dev/bus/usb without root.
final class PanelCamera extends BroadcastReceiver {
    private static final String TAG = "ArtifexCamera";

    private static final class SysCamera {
        final String usbPath;
        final String name;
        final int vid;
        final int pid;
        final File descriptorsFile;

        SysCamera(String usbPath, String name, int vid, int pid, File descriptorsFile) {
            this.usbPath = usbPath;
            this.name = name;
            this.vid = vid;
            this.pid = pid;
            this.descriptorsFile = descriptorsFile;
        }
    }

    private final Context context;
    private final UsbManager usb;
    private boolean registered;
    private UsbDevice openDevice;
    private UsbDeviceConnection connection;
    private byte[] openDescriptors;
    private Bitmap decodeBitmap;
    private ByteBuffer decodeDirect;

    PanelCamera(Context context) {
        this.context = context.getApplicationContext();
        this.usb = context.getSystemService(UsbManager.class);
        IntentFilter filter = new IntentFilter();
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        this.context.registerReceiver(this, filter);
        this.registered = true;
    }

    @Override
    public void onReceive(Context c, Intent intent) {
        if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(intent.getAction())) {
            UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            synchronized (this) {
                if (dev != null && openDevice != null && dev.getDeviceId() == openDevice.getDeviceId()) {
                    closeStream();
                }
            }
        }
    }

    private static String readSmallFile(File f) {
        if (!f.isFile()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[256];
            int n = in.read(buf);
            if (n <= 0) return null;
            return new String(buf, 0, n, StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return null;
        }
    }

    private static byte[] readAllBytes(File f) {
        if (!f.isFile()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = in.read(buf, total, buf.length - total)) > 0) {
                total += n;
                if (total == buf.length) break;
            }
            if (total <= 0) return null;
            byte[] out = new byte[total];
            System.arraycopy(buf, 0, out, 0, total);
            return out;
        } catch (IOException e) {
            return null;
        }
    }

    private SysCamera findSysUvcCamera() {
        File usbRoot = new File("/sys/bus/usb/devices");
        File[] entries = usbRoot.listFiles();
        if (entries == null) return null;
        for (File intf : entries) {
            String name = intf.getName();
            if (!name.contains(":")) continue;
            String cls = readSmallFile(new File(intf, "bInterfaceClass"));
            String sub = readSmallFile(new File(intf, "bInterfaceSubClass"));
            if (!"0e".equalsIgnoreCase(cls) || !"01".equalsIgnoreCase(sub)) continue;
            String devName = name.substring(0, name.indexOf(':'));
            File usbDevDir = new File(usbRoot, devName);
            try {
                String busStr = readSmallFile(new File(usbDevDir, "busnum"));
                String devStr = readSmallFile(new File(usbDevDir, "devnum"));
                if (busStr == null || devStr == null) continue;
                int bus = Integer.parseInt(busStr);
                int dev = Integer.parseInt(devStr);
                String usbPath = String.format(Locale.US, "/dev/bus/usb/%03d/%03d", bus, dev);
                String vidStr = readSmallFile(new File(usbDevDir, "idVendor"));
                String pidStr = readSmallFile(new File(usbDevDir, "idProduct"));
                int vid = vidStr != null ? Integer.parseInt(vidStr, 16) : 0;
                int pid = pidStr != null ? Integer.parseInt(pidStr, 16) : 0;
                String prod = readSmallFile(new File(usbDevDir, "product"));
                if (prod == null || prod.isEmpty()) {
                    prod = String.format(Locale.US, "USB Camera %04x:%04x", vid, pid);
                }
                File descFile = new File(usbDevDir, "descriptors");
                return new SysCamera(usbPath, prod, vid, pid, descFile);
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    private UsbDevice findUsbDeviceByPath(String usbPath) {
        if (usb == null) return null;
        HashMap<String, UsbDevice> devices = usb.getDeviceList();
        if (devices == null) return null;
        UsbDevice direct = devices.get(usbPath);
        if (direct != null) return direct;
        for (UsbDevice dev : devices.values()) {
            if (usbPath.equals(dev.getDeviceName())) return dev;
        }
        return null;
    }

    private void grantIfNeeded(UsbDevice dev) {
        if (usb.hasPermission(dev)) return;
        try {
            Method grant = UsbManager.class.getMethod("grantPermission", UsbDevice.class, String.class);
            grant.invoke(usb, dev, context.getPackageName());
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "grantPermission(device, pkg) failed", e);
            try {
                Method grant = UsbManager.class.getMethod("grantPermission", UsbDevice.class);
                grant.invoke(usb, dev);
            } catch (ReflectiveOperationException | RuntimeException e2) {
                Log.w(TAG, "grantPermission(device) failed", e2);
            }
        }
    }

    synchronized String info() {
        JSONObject out = new JSONObject();
        try {
            SysCamera cam = findSysUvcCamera();
            if (cam == null || findUsbDeviceByPath(cam.usbPath) == null) {
                out.put("connected", false);
                return out.toString();
            }
            out.put("connected", true);
            out.put("name", cam.name);
            out.put("vid", cam.vid);
            out.put("pid", cam.pid);
            return out.toString();
        } catch (JSONException e) {
            return "{\"connected\":false}";
        }
    }

    synchronized int open() {
        closeStream();
        SysCamera cam = findSysUvcCamera();
        if (cam == null) return -1;
        UsbDevice dev = findUsbDeviceByPath(cam.usbPath);
        if (dev == null) {
            Log.w(TAG, "UsbManager does not list " + cam.usbPath);
            return -1;
        }
        grantIfNeeded(dev);
        UsbDeviceConnection conn = usb.openDevice(dev);
        if (conn == null) {
            Log.w(TAG, "UsbManager.openDevice returned null for " + cam.usbPath);
            return -1;
        }
        byte[] raw = readAllBytes(cam.descriptorsFile);
        if (raw == null || raw.length == 0) {
            raw = conn.getRawDescriptors();
        }
        openDevice = dev;
        connection = conn;
        openDescriptors = raw;
        return conn.getFileDescriptor();
    }

    synchronized byte[] descriptors() {
        return openDescriptors;
    }

    synchronized void closeStream() {
        if (connection != null) {
            try {
                connection.close();
            } catch (RuntimeException ignored) {
            }
            connection = null;
        }
        openDevice = null;
        openDescriptors = null;
    }

    // Decode MJPEG frame using Android's NEON libjpeg-turbo into a reusable DirectByteBuffer:
    // [u32_le width, u32_le height, rgba_bytes...]. Passes srcW/srcH to skip the bounds pass.
    synchronized ByteBuffer decodeJpeg(byte[] jpeg, int srcW, int srcH, int maxDim) {
        if (jpeg == null || jpeg.length < 4) return null;
        int w = srcW;
        int h = srcH;
        if (w <= 0 || h <= 0) {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, bounds);
            w = bounds.outWidth;
            h = bounds.outHeight;
            if (w <= 0 || h <= 0) return null;
        }

        int sample = 1;
        while ((w / (sample * 2)) >= maxDim && (h / (sample * 2)) >= (maxDim / 2)) {
            sample *= 2;
        }

        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        opts.inMutable = true;
        if (decodeBitmap != null && !decodeBitmap.isRecycled()
                && decodeBitmap.getWidth() == w / sample
                && decodeBitmap.getHeight() == h / sample) {
            opts.inBitmap = decodeBitmap;
        }

        Bitmap bmp;
        try {
            bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, opts);
        } catch (IllegalArgumentException e) {
            opts.inBitmap = null;
            bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, opts);
        }
        if (bmp == null) return null;
        decodeBitmap = bmp;

        int bw = bmp.getWidth();
        int bh = bmp.getHeight();
        int needed = 8 + bw * bh * 4;
        if (decodeDirect == null || decodeDirect.capacity() < needed) {
            decodeDirect = ByteBuffer.allocateDirect(needed).order(ByteOrder.LITTLE_ENDIAN);
        }
        decodeDirect.clear();
        decodeDirect.putInt(bw);
        decodeDirect.putInt(bh);
        bmp.copyPixelsToBuffer(decodeDirect);
        decodeDirect.flip();
        return decodeDirect;
    }

    synchronized void close() {
        closeStream();
        if (decodeBitmap != null) {
            decodeBitmap.recycle();
            decodeBitmap = null;
        }
        decodeDirect = null;
        if (registered) {
            try {
                context.unregisterReceiver(this);
            } catch (RuntimeException ignored) {
            }
            registered = false;
        }
    }
}
