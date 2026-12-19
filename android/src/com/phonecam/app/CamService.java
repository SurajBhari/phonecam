package com.phonecam.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Range;
import android.util.Size;
import android.util.SizeF;
import android.view.OrientationEventListener;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Owns the camera, the TCP stream server, discovery and the camera settings.
 * Wire format (both directions): [1 byte type][4 byte big-endian length][payload]
 *   'J' = UTF-8 JSON (state from phone, commands from PC)
 *   'F' = frame from phone: [2 byte rotation degrees][JPEG bytes]
 *   'P' = keep-alive, empty
 * Every change, from the phone UI or the PC, goes through here and is pushed to both.
 */
public class CamService extends Service {
    public static final int TCP_PORT = 5757;
    public static final int UDP_PORT = 5758;
    public static final int BEACON_PORT = 5759;
    private static final String CHANNEL = "phonecam";
    private static final int JPEG_QUALITY = 80;
    private static final long MAX_SHUTTER_NS = 125_000_000L; // 1/8 s

    public interface Listener {
        void onStateChanged();
        void onFrame(byte[] jpeg, int rotation);
    }

    public static class CamInfo {
        String key, logicalId, physicalId, label, shortLabel;
        boolean front;
        int sensorOrientation;
        StreamConfigurationMap map;
        CameraCharacteristics chars;      // the lens actually streamed (physical when set)
        CameraCharacteristics logicalChars;
    }

    private static CamService instance;
    static CamService get() { return instance; }

    final List<CamInfo> cameras = new CopyOnWriteArrayList<>();
    volatile String currentKey;
    volatile boolean on = true;
    volatile String error;
    volatile String clientAddr;
    volatile String streamSize = "";
    volatile int lastRotation;
    volatile boolean onAir;   // the PC reports a video app is using the webcam right now
    final CamSettings settings = new CamSettings();
    volatile JSONObject caps = new JSONObject();

    private Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private HandlerThread camThread;
    private Handler cam;
    private CameraManager cm;
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private CamInfo openInfo;
    private Size openSize;
    private int generation;
    private volatile int deviceOrientation;
    private OrientationEventListener orientationListener;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private WifiManager.MulticastLock multicastLock;
    private volatile boolean running;
    private ServerSocket serverSocket;
    private DatagramSocket udpSocket;
    private volatile Client client;
    private long lastPreviewMs;
    private SharedPreferences prefs;

    // ---------- lifecycle ----------

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        running = true;
        cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        prefs = getSharedPreferences("phonecam", MODE_PRIVATE);
        camThread = new HandlerThread("cam");
        camThread.start();
        cam = new Handler(camThread.getLooper());

        startForegroundNotification();

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phonecam:stream");
        wakeLock.acquire();
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "phonecam");
        wifiLock.acquire();
        multicastLock = wm.createMulticastLock("phonecam");
        multicastLock.acquire();

        orientationListener = new OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int o) {
                if (o != ORIENTATION_UNKNOWN) deviceOrientation = ((o + 45) / 90 * 90) % 360;
            }
        };
        if (orientationListener.canDetectOrientation()) orientationListener.enable();

        cam.post(() -> {
            enumerateCameras();
            settings.load(prefs.getString("settings", null));
            String saved = prefs.getString("camera", null);
            currentKey = find(saved) != null ? saved : (cameras.isEmpty() ? null : cameras.get(0).key);
            on = prefs.getBoolean("on", true);
            openCamera();
        });
        new Thread(this::serverLoop, "tcp").start();
        new Thread(this::discoveryLoop, "udp").start();
        new Thread(this::beaconLoop, "beacon").start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) { return START_NOT_STICKY; }

    @Override
    public void onDestroy() {
        running = false;
        instance = null;
        orientationListener.disable();
        closeQuietly(serverSocket);
        if (udpSocket != null) udpSocket.close();
        Client c = client;
        if (c != null) c.close();
        cam.post(() -> { closeCamera(); camThread.quitSafely(); });
        if (wakeLock.isHeld()) wakeLock.release();
        if (wifiLock.isHeld()) wifiLock.release();
        if (multicastLock.isHeld()) multicastLock.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private void startForegroundNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "PhoneCam", NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = b.setContentTitle("PhoneCam is ready")
                .setContentText("Your PC can use this phone as a webcam")
                .setSmallIcon(R.drawable.ic_notify)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        else startForeground(1, n);
    }

    // ---------- public controls (UI or network) ----------

    void setListener(Listener l) { listener = l; }

    void selectCamera(String key) {
        cam.post(() -> {
            if (key == null || key.equals(currentKey) || find(key) == null) return;
            currentKey = key;
            settings.resetForNewCamera();
            persist();
            openCamera();
        });
    }

    void setOn(boolean value) {
        cam.post(() -> {
            if (on == value) return;
            on = value;
            persist();
            openCamera();
        });
    }

    /** Generic setting change; resolution reopens the camera, everything else updates the live request. */
    void setSetting(String key, Object value) {
        cam.post(() -> {
            if (!settings.set(key, value)) return;
            persist();
            if ("res".equals(key)) openCamera();
            else { applyRequest(false); notifyState(); }
        });
    }

    /** Tap / click to focus and meter. x, y are 0..1 in the un-rotated camera image. */
    void focusAt(float x, float y) {
        cam.post(() -> {
            settings.focus = "point";
            settings.point = new float[]{clamp01(x), clamp01(y)};
            persist();
            applyRequest(true);
            notifyState();
        });
    }

    void resetFocus() { setSetting("focus", "auto"); }

    static String localIp() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    private void persist() {
        prefs.edit().putString("settings", settings.toJson().toString())
                .putString("camera", currentKey).putBoolean("on", on).apply();
    }

    // ---------- cameras ----------

    private void enumerateCameras() {
        cameras.clear();
        try {
            for (String id : cm.getCameraIdList()) addCamera(id);
            // two lenses with the same focal length (e.g. a logical camera and its main lens) need telling apart
            for (CamInfo a : cameras)
                for (CamInfo b : cameras)
                    if (a != b && a.shortLabel.equals(b.shortLabel) && b.physicalId != null)
                        b.shortLabel = b.shortLabel + " · lens " + b.physicalId;
        } catch (Exception e) {
            error = "Cannot list cameras: " + e.getMessage();
        }
    }

    private void addCamera(String id) {
        try {
            CameraCharacteristics ch = cm.getCameraCharacteristics(id);
            Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
            boolean front = facing != null && facing == CameraMetadata.LENS_FACING_FRONT;
            String side = front ? "Front" : (facing != null && facing == CameraMetadata.LENS_FACING_EXTERNAL ? "External" : "Back");
            CamInfo ci = describe(id, null, ch, ch, side, front);
            if (ci.map != null) cameras.add(ci);

            // Lenses hidden behind a logical multi-camera (ultra-wide, tele...) are streamed individually.
            if (Build.VERSION.SDK_INT >= 28 && hasCap(ch, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)) {
                for (String p : ch.getPhysicalCameraIds()) {
                    CamInfo pi = describe(id, p, cm.getCameraCharacteristics(p), ch, side, front);
                    if (pi.map != null) cameras.add(pi);
                }
            }
        } catch (Exception ignored) { }
    }

    private static CamInfo describe(String logicalId, String physicalId, CameraCharacteristics ch,
                                    CameraCharacteristics logical, String side, boolean front) {
        CamInfo ci = new CamInfo();
        ci.logicalId = logicalId;
        ci.physicalId = physicalId;
        ci.key = physicalId == null ? logicalId : logicalId + ":" + physicalId;
        ci.front = front;
        ci.chars = ch;
        ci.logicalChars = logical;
        Integer so = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
        ci.sensorOrientation = so == null ? 0 : so;
        ci.map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        int eq = equivalentFocal(ch);
        String kind = eq <= 0 ? "camera" : eq < 20 ? "ultra-wide" : eq > 40 ? "tele" : "wide";
        String mm = eq > 0 ? eq + "mm" : "";
        ci.shortLabel = (front ? "Front " : "") + (eq > 0 ? mm : "Cam " + ci.key);
        ci.label = side + " " + kind + (eq > 0 ? " " + mm : "") + (physicalId != null ? " (lens " + physicalId + ")" : " (id " + logicalId + ")");
        return ci;
    }

    /** 35mm-equivalent focal length, which tells wide / ultra-wide / tele apart. */
    private static int equivalentFocal(CameraCharacteristics ch) {
        float[] f = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF s = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (f == null || f.length == 0 || s == null || s.getWidth() <= 0) return 0;
        return (int) Math.round(f[0] * 43.27 / Math.hypot(s.getWidth(), s.getHeight()));
    }

    private static boolean hasCap(CameraCharacteristics ch, int cap) {
        int[] caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps != null) for (int c : caps) if (c == cap) return true;
        return false;
    }

    private static boolean contains(int[] arr, int v) {
        if (arr != null) for (int a : arr) if (a == v) return true;
        return false;
    }

    CamInfo find(String key) {
        if (key == null) return null;
        for (CamInfo c : cameras) if (c.key.equals(key)) return c;
        return null;
    }

    private static Size chooseSize(StreamConfigurationMap map, String res) {
        int tw = "1080p".equals(res) ? 1920 : 1280, th = "1080p".equals(res) ? 1080 : 720;
        Size best = null;
        double bestScore = Double.MAX_VALUE;
        for (Size s : map.getOutputSizes(ImageFormat.YUV_420_888)) {
            double aspect = Math.abs((double) s.getWidth() / s.getHeight() - 16.0 / 9.0) * 4;
            double area = Math.abs(Math.log((double) s.getWidth() * s.getHeight() / (tw * th)));
            if (aspect + area < bestScore) { bestScore = aspect + area; best = s; }
        }
        return best;
    }

    // ---------- capabilities and the capture request ----------

    private JSONObject buildCaps(CamInfo ci) {
        JSONObject o = new JSONObject();
        try {
            CameraCharacteristics ch = ci.chars, lc = ci.logicalChars;
            Range<Integer> ae = lc.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
            android.util.Rational step = lc.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
            if (ae != null && step != null && ae.getUpper() > ae.getLower())
                o.put("ae_comp", new JSONArray().put(ae.getLower()).put(ae.getUpper()).put(step.doubleValue()));
            if (hasCap(lc, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)) {
                Range<Integer> iso = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
                Range<Long> exp = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
                if (iso != null && exp != null) {
                    o.put("iso", new JSONArray().put(iso.getLower()).put(iso.getUpper()));
                    o.put("shutter", new JSONArray().put(exp.getLower()).put(Math.min(exp.getUpper(), MAX_SHUTTER_NS)));
                }
            }
            Float minFocus = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            o.put("focus_min", minFocus == null ? 0 : minFocus);
            int[] afModes = lc.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            o.put("af", contains(afModes, CameraMetadata.CONTROL_AF_MODE_AUTO));
            Integer maxAf = lc.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
            Integer maxAe = lc.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
            o.put("tap", (maxAf != null && maxAf > 0) || (maxAe != null && maxAe > 0));
            JSONArray awb = new JSONArray();
            int[] awbModes = lc.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES);
            for (String name : CamSettings.AWB_NAMES) if (contains(awbModes, CamSettings.awbMode(name))) awb.put(name);
            o.put("awb", awb);
            Boolean flash = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
            o.put("torch", flash != null && flash);
            JSONArray ab = new JSONArray();
            int[] abModes = lc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES);
            for (String name : CamSettings.ANTIBAND_NAMES) if (contains(abModes, CamSettings.antibandMode(name))) ab.put(name);
            o.put("antiband", ab);
            float[] zoom = zoomRange(ci);
            o.put("zoom", new JSONArray().put(zoom[0]).put(zoom[1]));
            o.put("stab", contains(lc.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES),
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON));
            JSONArray res = new JSONArray().put("720p");
            Size big = chooseSize(ci.map, "1080p");
            if (big != null && big.getWidth() >= 1600) res.put("1080p");
            o.put("res", res);
            o.put("low_light", lowLightRange(ci) != null);
        } catch (Exception ignored) { }
        return o;
    }

    private static boolean useZoomRatio(CamInfo ci) {
        return Build.VERSION.SDK_INT >= 30 && ci.logicalChars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null;
    }

    private static float[] zoomRange(CamInfo ci) {
        if (useZoomRatio(ci)) {
            Range<Float> r = ci.logicalChars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
            return new float[]{r.getLower(), r.getUpper()};
        }
        Float max = ci.logicalChars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
        return new float[]{1f, max == null ? 1f : max};
    }

    private static Range<Integer> fpsRange(CamInfo ci, boolean lowLight) {
        if (lowLight) {
            Range<Integer> r = lowLightRange(ci);
            if (r != null) return r;
        }
        Range<Integer>[] ranges = ci.logicalChars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        Range<Integer> best = null;
        if (ranges != null) for (Range<Integer> r : ranges)
            if (r.getUpper() == 30 && (best == null || r.getLower() > best.getLower())) best = r;
        return best;
    }

    /** A range that lets the frame rate drop (longer exposures) in dim rooms, e.g. [7, 30]. */
    private static Range<Integer> lowLightRange(CamInfo ci) {
        Range<Integer>[] ranges = ci.logicalChars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        Range<Integer> best = null;
        if (ranges != null) for (Range<Integer> r : ranges)
            if (r.getUpper() == 30 && r.getLower() < 30 && (best == null || r.getLower() < best.getLower())) best = r;
        return best;
    }

    private Rect cropForZoom(CamInfo ci, float zoom) {
        Rect a = ci.logicalChars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        int w = Math.round(a.width() / zoom), h = Math.round(a.height() / zoom);
        int l = (a.width() - w) / 2, t = (a.height() - h) / 2;
        return new Rect(l, t, l + w, t + h);
    }

    /** Maps a 0..1 point of the streamed image to a metering rectangle in sensor coordinates. */
    private MeteringRectangle meteringFor(CamInfo ci, float nx, float ny, float zoom) {
        Rect a = ci.logicalChars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        // with CONTROL_ZOOM_RATIO the region coordinates are already post-zoom: the full active array
        Rect vis = useZoomRatio(ci) ? new Rect(0, 0, a.width(), a.height()) : cropForZoom(ci, zoom);
        float outAspect = openSize.getWidth() / (float) openSize.getHeight();
        float vw = vis.width(), vh = vis.height(), left = vis.left, top = vis.top;
        if (vw / vh > outAspect) { float nw = vh * outAspect; left += (vw - nw) / 2; vw = nw; }
        else { float nh = vw / outAspect; top += (vh - nh) / 2; vh = nh; }
        int cx = Math.round(left + nx * vw), cy = Math.round(top + ny * vh);
        int half = Math.round(vw * 0.06f);
        Rect r = new Rect(Math.max(vis.left, cx - half), Math.max(vis.top, cy - half),
                Math.min(vis.right - 1, cx + half), Math.min(vis.bottom - 1, cy + half));
        return new MeteringRectangle(r, MeteringRectangle.METERING_WEIGHT_MAX);
    }

    /** Builds the repeating request from the settings. triggerAf runs a one-shot autofocus at the tap point. */
    private void applyRequest(boolean triggerAf) {
        if (session == null || device == null || reader == null || openInfo == null) return;
        CamInfo ci = openInfo;
        CamSettings s = settings;
        JSONObject c = caps;
        try {
            CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            b.addTarget(reader.getSurface());
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            Range<Integer> fps = fpsRange(ci, s.lowLight);
            if (fps != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps);

            JSONArray iso = c.optJSONArray("iso"), sh = c.optJSONArray("shutter");
            if (s.manualExposure && iso != null && sh != null) {
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
                int isoV = Math.max(iso.getInt(0), Math.min(iso.getInt(1), s.iso));
                long shV = Math.max(sh.getLong(0), Math.min(sh.getLong(1), s.shutterNs));
                b.set(CaptureRequest.SENSOR_SENSITIVITY, isoV);
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shV);
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, Math.max(shV, 33_333_333L));
            } else {
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                JSONArray ae = c.optJSONArray("ae_comp");
                if (ae != null) b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                        Math.max(ae.getInt(0), Math.min(ae.getInt(1), s.aeComp)));
                b.set(CaptureRequest.CONTROL_AE_LOCK, s.aeLock);
            }
            b.set(CaptureRequest.FLASH_MODE, s.torch && c.optBoolean("torch")
                    ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
            b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CamSettings.antibandMode(s.antiband));
            b.set(CaptureRequest.CONTROL_AWB_MODE, CamSettings.awbMode(s.awb));

            float[] zr = zoomRange(ci);
            float zoom = Math.max(zr[0], Math.min(zr[1], s.zoom));
            if (useZoomRatio(ci)) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);
            else if (zoom > 1.001f) b.set(CaptureRequest.SCALER_CROP_REGION, cropForZoom(ci, zoom));

            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, s.stabilization && c.optBoolean("stab")
                    ? CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON : CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);

            double minFocus = c.optDouble("focus_min", 0);
            boolean point = "point".equals(s.focus) && s.point != null && c.optBoolean("tap");
            if ("manual".equals(s.focus) && minFocus > 0) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, (float) Math.max(0, Math.min(minFocus, s.focusDistance)));
            } else if (point) {
                MeteringRectangle[] region = {meteringFor(ci, s.point[0], s.point[1], zoom)};
                b.set(CaptureRequest.CONTROL_AF_MODE, c.optBoolean("af")
                        ? CaptureRequest.CONTROL_AF_MODE_AUTO : CaptureRequest.CONTROL_AF_MODE_OFF);
                Integer maxAf = ci.logicalChars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
                Integer maxAe = ci.logicalChars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
                if (maxAf != null && maxAf > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, region);
                if (maxAe != null && maxAe > 0 && !s.manualExposure) b.set(CaptureRequest.CONTROL_AE_REGIONS, region);
            } else {
                int[] modes = ci.logicalChars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
                if (contains(modes, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO))
                    b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
            }

            session.setRepeatingRequest(b.build(), null, cam);
            if (point && triggerAf && c.optBoolean("af")) {
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
                session.capture(b.build(), null, cam);
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
                session.capture(b.build(), null, cam);
            }
        } catch (Exception e) {
            // A rejected value must not kill the stream: fall back to defaults once.
            if (!s.isDefault()) {
                s.resetAll();
                persist();
                error = "That setting isn't supported by this camera, so settings were reset";
                applyRequest(false);
                notifyState();
            }
        }
    }

    // ---------- open / close ----------

    /** Runs on the camera thread. Reopens (or just closes) the camera to match currentKey / on / res. */
    private void openCamera() {
        closeCamera();
        final int gen = ++generation;
        error = null;
        CamInfo ci = find(currentKey);
        if (ci != null) caps = buildCaps(ci);
        if (!on || ci == null) {
            if (ci == null && cameras.isEmpty()) error = "No cameras found on this phone";
            notifyState();
            return;
        }
        Size size = chooseSize(ci.map, settings.res);
        openSize = size;
        openInfo = ci;
        streamSize = size.getWidth() + "×" + size.getHeight();
        reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 3);
        final ImageReader r = reader;
        reader.setOnImageAvailableListener(rd -> onImage(rd, ci), cam);
        try {
            cm.openCamera(ci.logicalId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice d) {
                    if (gen != generation) { d.close(); return; }
                    device = d;
                    createSession(ci, r, gen);
                }

                @Override
                public void onDisconnected(CameraDevice d) {
                    d.close();
                    if (gen == generation) { device = null; fail("Another app is using the camera. Retrying…"); }
                }

                @Override
                public void onError(CameraDevice d, int code) {
                    d.close();
                    if (gen == generation) { device = null; fail("Camera error " + code + ". Retrying…"); }
                }
            }, cam);
        } catch (Exception e) {
            fail("Cannot open the camera: " + e.getMessage());
        }
        notifyState();
    }

    private void createSession(CamInfo ci, ImageReader r, int gen) {
        CameraCaptureSession.StateCallback cb = new CameraCaptureSession.StateCallback() {
            @Override
            public void onConfigured(CameraCaptureSession s) {
                if (gen != generation) { s.close(); return; }
                session = s;
                applyRequest("point".equals(settings.focus));
            }

            @Override
            public void onConfigureFailed(CameraCaptureSession s) {
                if (gen == generation) failNoRetry("This lens can't stream on this phone. Pick another one.");
            }
        };
        try {
            Surface surface = r.getSurface();
            if (Build.VERSION.SDK_INT >= 28) {
                OutputConfiguration oc = new OutputConfiguration(surface);
                if (ci.physicalId != null) oc.setPhysicalCameraId(ci.physicalId);
                device.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                        Collections.singletonList(oc), cam::post, cb));
            } else {
                device.createCaptureSession(Collections.singletonList(surface), cb, cam);
            }
        } catch (Exception e) {
            fail("Cannot configure the camera: " + e.getMessage());
        }
    }

    /** Camera failures are often temporary (another app grabbed it, HAL hiccup): retry while on. */
    private void fail(String msg) {
        failNoRetry(msg);
        final int gen = generation;
        cam.postDelayed(() -> { if (gen == generation && on && running) openCamera(); }, 3000);
    }

    private void failNoRetry(String msg) {
        error = msg;
        closeCamera();
        notifyState();
    }

    private void closeCamera() {
        if (session != null) { try { session.close(); } catch (Exception ignored) { } session = null; }
        if (device != null) { device.close(); device = null; }
        if (reader != null) { reader.close(); reader = null; }
    }

    // ---------- frames ----------

    private void onImage(ImageReader r, CamInfo ci) {
        Image img;
        try {
            img = r.acquireLatestImage();
        } catch (IllegalStateException e) {
            return;
        }
        if (img == null) return;
        Client c = client;
        long now = System.currentTimeMillis();
        boolean wantPreview = listener != null && now - lastPreviewMs > 40;
        if (c == null && !wantPreview) { img.close(); return; }
        byte[] jpeg;
        int w = img.getWidth(), h = img.getHeight();
        try {
            byte[] nv21 = toNv21(img);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(w * h / 4);
            new YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(new Rect(0, 0, w, h), JPEG_QUALITY, bos);
            jpeg = bos.toByteArray();
        } finally {
            img.close();
        }
        int rotation = ci.front
                ? (ci.sensorOrientation - deviceOrientation + 360) % 360
                : (ci.sensorOrientation + deviceOrientation) % 360;
        lastRotation = rotation;
        if (c != null) c.offerFrame(jpeg, rotation);
        Listener l = listener;
        if (wantPreview && l != null) {
            lastPreviewMs = now;
            l.onFrame(jpeg, rotation); // listener decodes off the main thread
        }
    }

    private static byte[] toNv21(Image image) {
        int w = image.getWidth(), h = image.getHeight();
        byte[] out = new byte[w * h * 3 / 2];
        Image.Plane[] p = image.getPlanes();
        ByteBuffer yb = p[0].getBuffer();
        int yRow = p[0].getRowStride(), yPix = p[0].getPixelStride();
        int pos = 0;
        if (yPix == 1 && yRow == w) {
            yb.get(out, 0, w * h);
            pos = w * h;
        } else {
            byte[] row = new byte[yRow];
            for (int r = 0; r < h; r++) {
                yb.position(r * yRow);
                yb.get(row, 0, Math.min(yRow, yb.remaining()));
                if (yPix == 1) System.arraycopy(row, 0, out, pos, w);
                else for (int c = 0; c < w; c++) out[pos + c] = row[c * yPix];
                pos += w;
            }
        }
        ByteBuffer ub = p[1].getBuffer(), vb = p[2].getBuffer();
        byte[] u = new byte[ub.remaining()], v = new byte[vb.remaining()];
        ub.get(u);
        vb.get(v);
        int uvRow = p[1].getRowStride(), uvPix = p[1].getPixelStride();
        for (int r = 0; r < h / 2; r++) {
            int base = r * uvRow;
            for (int c = 0; c < w / 2; c++) {
                int i = base + c * uvPix;
                out[pos++] = v[i];
                out[pos++] = u[i];
            }
        }
        return out;
    }

    // ---------- state ----------

    JSONObject stateJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "state");
            o.put("device", Build.MANUFACTURER + " " + Build.MODEL);
            o.put("version", BuildConfigVersion.name(this));
            JSONArray arr = new JSONArray();
            for (CamInfo c : cameras)
                arr.put(new JSONObject().put("id", c.key).put("label", c.label).put("short", c.shortLabel).put("front", c.front));
            o.put("cameras", arr);
            o.put("camera", currentKey == null ? JSONObject.NULL : currentKey);
            o.put("on", on);
            o.put("size", streamSize);
            o.put("error", error == null ? JSONObject.NULL : error);
            o.put("caps", caps);
            o.put("settings", settings.toJson());
        } catch (Exception ignored) { }
        return o;
    }

    private void notifyState() {
        Client c = client;
        if (c != null) c.offerState(stateJson().toString());
        main.post(() -> { if (listener != null) listener.onStateChanged(); });
    }

    // ---------- network ----------
    // Each loop restarts itself after errors (Wi-Fi switch, port briefly busy...) until the service stops.

    private void serverLoop() {
        while (running) {
            try {
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(TCP_PORT));
                serverSocket = ss;
                while (running) {
                    Socket s = ss.accept();
                    Client old = client;
                    if (old != null) old.close();
                    Client c = new Client(s);
                    client = c;
                    clientAddr = s.getInetAddress().getHostAddress();
                    c.start();
                    notifyState();
                }
            } catch (IOException e) {
                closeQuietly(serverSocket);
                pause(1000);
            }
        }
    }

    private byte[] announcement() throws org.json.JSONException {
        JSONObject o = new JSONObject();
        o.put("phonecam", 1);
        o.put("name", Build.MANUFACTURER + " " + Build.MODEL);
        o.put("port", TCP_PORT);
        return o.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Answers PC probes (broadcast or unicast) on UDP_PORT. */
    private void discoveryLoop() {
        while (running) {
            try {
                DatagramSocket s = new DatagramSocket(null);
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(UDP_PORT));
                s.setBroadcast(true);
                udpSocket = s;
                byte[] buf = new byte[256];
                while (running) {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    s.receive(pkt);
                    String msg = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                    if (!msg.startsWith("PHONECAM?")) continue;
                    byte[] data = announcement();
                    s.send(new DatagramPacket(data, data.length, pkt.getAddress(), pkt.getPort()));
                }
            } catch (Exception e) {
                if (udpSocket != null) udpSocket.close();
                pause(1000);
            }
        }
    }

    /** Announces this phone every 2 s so the PC finds it without probing. */
    private void beaconLoop() {
        while (running) {
            try (DatagramSocket s = new DatagramSocket()) {
                s.setBroadcast(true);
                while (running) {
                    byte[] data = announcement();
                    for (InetAddress b : broadcastAddresses()) {
                        try { s.send(new DatagramPacket(data, data.length, b, BEACON_PORT)); } catch (IOException ignored) { }
                    }
                    pause(2000);
                }
            } catch (Exception e) {
                pause(2000);
            }
        }
    }

    private static List<InetAddress> broadcastAddresses() {
        List<InetAddress> out = new ArrayList<>();
        try {
            out.add(InetAddress.getByName("255.255.255.255"));
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses())
                    if (ia.getBroadcast() != null) out.add(ia.getBroadcast());
            }
        } catch (Exception ignored) { }
        return out;
    }

    private static void pause(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    private static float clamp01(float v) { return Math.max(0f, Math.min(1f, v)); }

    private void onCommand(String json) {
        try {
            JSONObject o = new JSONObject(json);
            switch (o.optString("cmd")) {
                case "select": selectCamera(o.getString("camera")); break;
                case "power": setOn(o.getBoolean("on")); break;
                case "hello": notifyState(); break;
                case "restart": cam.post(this::openCamera); break; // PC watchdog: frames stalled
                case "set": setSetting(o.getString("key"), o.get("value")); break;
                case "focus_at": focusAt((float) o.getDouble("x"), (float) o.getDouble("y")); break;
                case "reset_focus": resetFocus(); break;
                case "tally": onAir = o.getBoolean("on"); notifyState(); break;
                default: break;
            }
        } catch (Exception ignored) { }
    }

    private static void closeQuietly(java.io.Closeable c) {
        try { if (c != null) c.close(); } catch (IOException ignored) { }
    }

    /** One connected PC. A writer thread sends the newest state and newest frame, dropping stale frames. */
    private class Client {
        final Socket socket;
        private final Object lock = new Object();
        private String pendingState;
        private byte[] pendingFrame;
        private int pendingRotation;
        private volatile boolean closed;

        Client(Socket s) { socket = s; }

        void start() {
            pendingState = stateJson().toString();
            new Thread(this::writeLoop, "tcp-write").start();
            new Thread(this::readLoop, "tcp-read").start();
        }

        void offerState(String s) {
            synchronized (lock) { pendingState = s; lock.notify(); }
        }

        void offerFrame(byte[] jpeg, int rotation) {
            synchronized (lock) { pendingFrame = jpeg; pendingRotation = rotation; lock.notify(); }
        }

        private void writeLoop() {
            try {
                socket.setTcpNoDelay(true);
                DataOutputStream out = new DataOutputStream(new java.io.BufferedOutputStream(socket.getOutputStream(), 1 << 16));
                while (!closed) {
                    String st;
                    byte[] fr;
                    int rot;
                    synchronized (lock) {
                        if (!closed && pendingState == null && pendingFrame == null) lock.wait(1000);
                        st = pendingState; fr = pendingFrame; rot = pendingRotation;
                        pendingState = null; pendingFrame = null;
                    }
                    if (st != null) {
                        byte[] b = st.getBytes(StandardCharsets.UTF_8);
                        out.writeByte('J'); out.writeInt(b.length); out.write(b);
                    }
                    if (fr != null) {
                        out.writeByte('F'); out.writeInt(fr.length + 2); out.writeShort(rot); out.write(fr);
                    }
                    if (st == null && fr == null) {
                        out.writeByte('P'); out.writeInt(0); // keep-alive while the camera is off
                    }
                    out.flush();
                }
            } catch (Exception e) {
                // disconnected
            }
            close();
        }

        private void readLoop() {
            try {
                DataInputStream in = new DataInputStream(socket.getInputStream());
                while (!closed) {
                    int type = in.readUnsignedByte();
                    int len = in.readInt();
                    if (len < 0 || len > 1 << 20) break;
                    byte[] b = new byte[len];
                    in.readFully(b);
                    if (type == 'J') onCommand(new String(b, StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                // disconnected
            }
            close();
        }

        void close() {
            if (closed) return;
            closed = true;
            synchronized (lock) { lock.notify(); }
            closeQuietly(socket);
            if (client == this) {
                client = null;
                clientAddr = null;
                onAir = false;
                notifyState();
            }
        }
    }
}
