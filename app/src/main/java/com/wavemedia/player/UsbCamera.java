package com.wavemedia.player;

import android.app.Activity;
import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;

import com.herohan.uvcapp.CameraException;
import com.herohan.uvcapp.CameraHelper;
import com.herohan.uvcapp.ICameraHelper;
import com.serenegiant.usb.IFrameCallback;
import com.serenegiant.usb.Size;
import com.serenegiant.usb.UVCCamera;
import com.serenegiant.utils.UVCUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reads a plugged-in USB (UVC) camera directly, for screens whose Android doesn't offer
 * USB cameras to apps. The web player polls the latest frame as a JPEG over the JS bridge.
 * Frames stay on the device: they only go to the page, which analyses them locally.
 * All methods except the getters run on the main thread.
 */
final class UsbCamera {

    static final String ID_PREFIX = "usb:";
    // A fresh picture this often is plenty: the web player analyses about 4 per second
    private static final long FRAME_EVERY_MS = 150;
    private static final int JPEG_QUALITY = 80;
    private static final int MAX_WIDTH = 1280;

    private final Activity activity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService encoder = Executors.newSingleThreadExecutor();
    private final AtomicBoolean encoding = new AtomicBoolean(false);

    private ICameraHelper helper;
    private String wantedId;
    private boolean selected = false;

    private volatile String state = "idle";
    private volatile String label = "";
    private volatile String frame = "";
    private volatile long seq = 0;
    private volatile long lastEncodeAt = 0;
    private volatile int width = 0;
    private volatile int height = 0;

    UsbCamera(Activity activity) {
        this.activity = activity;
    }

    // ------------------------------------------------------------------ device list

    static String idOf(UsbDevice d) {
        return ID_PREFIX + d.getVendorId() + ":" + d.getProductId();
    }

    private static boolean isVideo(UsbDevice d) {
        if (d.getDeviceClass() == UsbConstants.USB_CLASS_VIDEO) return true;
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            if (d.getInterface(i).getInterfaceClass() == UsbConstants.USB_CLASS_VIDEO) return true;
        }
        return false;
    }

    private static String labelOf(UsbDevice d) {
        String name = Build.VERSION.SDK_INT >= 21 ? d.getProductName() : null;
        // "USB" in the name makes the web player prefer it over the screen's built-in camera
        return name == null || name.trim().isEmpty() ? "USB camera" : "USB camera: " + name.trim();
    }

    private UsbDevice find(String id) {
        UsbManager usb = (UsbManager) activity.getSystemService(Context.USB_SERVICE);
        if (usb == null || id == null) return null;
        for (UsbDevice d : usb.getDeviceList().values()) {
            if (isVideo(d) && idOf(d).equals(id)) return d;
        }
        return null;
    }

    /** JSON list of plugged-in USB cameras: [{"id":"usb:1234:5678","label":"USB camera: RC19"}]. */
    String listJson() {
        JSONArray out = new JSONArray();
        try {
            UsbManager usb = (UsbManager) activity.getSystemService(Context.USB_SERVICE);
            if (usb == null) return "[]";
            for (UsbDevice d : usb.getDeviceList().values()) {
                if (!isVideo(d)) continue;
                JSONObject o = new JSONObject();
                o.put("id", idOf(d));
                o.put("label", labelOf(d));
                out.put(o);
            }
        } catch (Exception ignored) { }
        return out.toString();
    }

    // ------------------------------------------------------------------ open / close

    /** Opens the camera with this id. Calling it again for the same camera only re-asks for access if needed. */
    void start(String id) {
        if (id == null) return;
        if (helper != null && id.equals(wantedId)) {
            if (!selected) select(find(id));
            return;
        }
        stop();
        UsbDevice device = find(id);
        if (device == null) {
            state = "not_found";
            return;
        }
        wantedId = id;
        label = labelOf(device);
        state = "waiting_permission";
        try {
            UVCUtils.init(activity.getApplication());
            helper = new CameraHelper();
            helper.setStateCallback(callback);
        } catch (Throwable e) {
            helper = null;
            state = "error";
            return;
        }
        // onAttach normally selects it; this is the backup if the library misses an already-plugged camera
        main.postDelayed(new Runnable() {
            @Override public void run() { select(find(wantedId)); }
        }, 1_500);
    }

    private void select(UsbDevice device) {
        if (helper == null || selected || device == null || !idOf(device).equals(wantedId)) return;
        selected = true;
        // Shows Android's "allow access to USB device" prompt the first time
        helper.selectDevice(device);
    }

    void stop() {
        main.removeCallbacksAndMessages(null);
        if (helper != null) {
            try {
                helper.release();
            } catch (Throwable ignored) { }
        }
        helper = null;
        wantedId = null;
        selected = false;
        frame = "";
        width = 0;
        height = 0;
        state = "idle";
    }

    /** Largest picture up to 1280 wide, preferring the camera's own JPEG mode (less USB bandwidth). */
    private static Size pickSize(List<Size> sizes) {
        if (sizes == null) return null;
        Size best = null;
        for (Size s : sizes) {
            if (s.width > MAX_WIDTH) continue;
            boolean mjpeg = s.type == UVCCamera.UVC_VS_FRAME_MJPEG;
            boolean bestMjpeg = best != null && best.type == UVCCamera.UVC_VS_FRAME_MJPEG;
            if (best == null
                    || (mjpeg && !bestMjpeg)
                    || (mjpeg == bestMjpeg && s.width * s.height > best.width * best.height)) {
                best = s;
            }
        }
        return best;
    }

    private final ICameraHelper.StateCallback callback = new ICameraHelper.StateCallback() {
        @Override
        public void onAttach(UsbDevice device) {
            select(device);
        }

        @Override
        public void onDeviceOpen(UsbDevice device, boolean isFirstOpen) {
            if (helper == null) return;
            state = "opening";
            try {
                Size size = pickSize(helper.getSupportedSizeList());
                if (size != null) helper.openCamera(size);
                else helper.openCamera();
            } catch (Throwable e) {
                helper.openCamera();
            }
        }

        @Override
        public void onCameraOpen(UsbDevice device) {
            if (helper == null) return;
            state = "starting";
            helper.startPreview();
            Size size = helper.getPreviewSize();
            if (size != null) {
                width = size.width;
                height = size.height;
            }
            helper.setFrameCallback(frameCallback, UVCCamera.PIXEL_FORMAT_NV21);
        }

        @Override
        public void onCameraClose(UsbDevice device) {
            if (helper != null) state = "closed";
        }

        @Override
        public void onDeviceClose(UsbDevice device) { }

        @Override
        public void onDetach(UsbDevice device) {
            if (idOf(device).equals(wantedId)) {
                selected = false;
                state = "detached";
            }
        }

        @Override
        public void onCancel(UsbDevice device) {
            // Someone tapped "Cancel" on the USB permission prompt
            selected = false;
            state = "denied";
        }

        @Override
        public void onError(UsbDevice device, CameraException e) {
            // Replaces the library's default pop-up message on the shop screen
            state = "error";
        }
    };

    private final IFrameCallback frameCallback = new IFrameCallback() {
        @Override
        public void onFrame(ByteBuffer buffer) {
            long now = SystemClock.elapsedRealtime();
            final int w = width;
            final int h = height;
            if (buffer == null || w <= 0 || h <= 0) return;
            if (now - lastEncodeAt < FRAME_EVERY_MS || !encoding.compareAndSet(false, true)) return;
            lastEncodeAt = now;
            // The library reuses the buffer, so copy it before handing it to the encoder
            final byte[] nv21 = new byte[buffer.remaining()];
            buffer.get(nv21);
            if (nv21.length < w * h * 3 / 2) {
                encoding.set(false);
                return;
            }
            encoder.execute(new Runnable() {
                @Override public void run() {
                    try {
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        new YuvImage(nv21, ImageFormat.NV21, w, h, null)
                                .compressToJpeg(new Rect(0, 0, w, h), JPEG_QUALITY, out);
                        frame = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
                        seq++;
                        state = "live";
                    } catch (Throwable ignored) {
                    } finally {
                        encoding.set(false);
                    }
                }
            });
        }
    };

    // ------------------------------------------------------------------ for the JS bridge (any thread)

    /** "<seq>|<base64 jpeg>" when a newer frame than `after` exists, else "". */
    String frameAfter(long after) {
        long s = seq;
        String f = frame;
        if (s <= after || f.isEmpty()) return "";
        return s + "|" + f;
    }

    String stateJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("state", state);
            o.put("label", label);
            o.put("width", width);
            o.put("height", height);
            return o.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    void shutdown() {
        stop();
        encoder.shutdownNow();
    }
}
