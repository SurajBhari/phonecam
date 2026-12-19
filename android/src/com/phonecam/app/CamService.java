package com.phonecam.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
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
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Owns the camera, the TCP stream server and the LAN discovery responder.
 * Wire format (both directions): [1 byte type][4 byte big-endian length][payload]
 *   'J' = UTF-8 JSON (state from phone, commands from PC)
 *   'F' = frame from phone: [2 byte rotation degrees][JPEG bytes]
 * Every change, from the phone UI or the PC, goes through here and is pushed to both.
 */
public class CamService extends Service {
    public static final int TCP_PORT = 5757;
    public static final int UDP_PORT = 5758;
    public static final int BEACON_PORT = 5759;
    private static final String CHANNEL = "phonecam";
    private static final int TARGET_W = 1280, TARGET_H = 720, JPEG_QUALITY = 75;

    public interface Listener {
        void onStateChanged();
        void onFrame(byte[] jpeg, int rotation);
    }

    public static class CamInfo {
        String key, logicalId, physicalId, label;
        boolean front;
        int sensorOrientation;
        StreamConfigurationMap map;
    }

    private static CamService instance;
    static CamService get() { return instance; }

    final List<CamInfo> cameras = new java.util.concurrent.CopyOnWriteArrayList<>();
    volatile String currentKey;
    volatile boolean on = true;
    volatile String error;
    volatile String clientAddr;
    volatile String streamSize = "";

    private Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private HandlerThread camThread;
    private Handler cam;
    private CameraManager cm;
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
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

    // ---------- lifecycle ----------

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        running = true;
        cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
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
            if (!cameras.isEmpty()) currentKey = cameras.get(0).key;
            openCamera();
        });
        new Thread(this::serverLoop, "tcp").start();
        new Thread(this::discoveryLoop, "udp").start();
        new Thread(this::beaconLoop, "beacon").start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        instance = null;
        orientationListener.disable();
        closeQuietly(serverSocket);
        if (udpSocket != null) udpSocket.close();
        Client c = client;
        if (c != null) c.close();
        cam.post(() -> {
            closeCamera();
            camThread.quitSafely();
        });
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
        Notification n = b.setContentTitle("PhoneCam is running")
                .setContentText("Webcam server on port " + TCP_PORT)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        else startForeground(1, n);
    }

    // ---------- public controls (called from UI or network) ----------

    void setListener(Listener l) { listener = l; }

    void selectCamera(String key) {
        cam.post(() -> {
            if (key == null || key.equals(currentKey) || find(key) == null) return;
            currentKey = key;
            openCamera();
        });
    }

    void setOn(boolean value) {
        cam.post(() -> {
            if (on == value) return;
            on = value;
            openCamera();
        });
    }

    static String localIp() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) { }
        return "no Wi-Fi";
    }

    // ---------- cameras ----------

    private void enumerateCameras() {
        cameras.clear();
        try {
            List<String> ids = new ArrayList<>(Arrays.asList(cm.getCameraIdList()));
            for (String id : ids) addCamera(id, null);
        } catch (CameraAccessException e) {
            error = "Cannot list cameras: " + e.getMessage();
        }
    }

    private void addCamera(String id, String parentLabel) {
        try {
            CameraCharacteristics ch = cm.getCameraCharacteristics(id);
            CamInfo ci = new CamInfo();
            ci.logicalId = id;
            ci.key = id;
            ci.map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
            ci.front = facing != null && facing == CameraMetadata.LENS_FACING_FRONT;
            Integer so = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
            ci.sensorOrientation = so == null ? 0 : so;
            String side = ci.front ? "Front" : (facing != null && facing == CameraMetadata.LENS_FACING_EXTERNAL ? "External" : "Back");
            ci.label = side + " " + lensDescription(ch) + " (id " + id + ")";
            if (ci.map != null) cameras.add(ci);

            // Lenses hidden behind a logical multi-camera (ultra-wide, tele...) are streamed individually.
            if (Build.VERSION.SDK_INT >= 28) {
                int[] caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
                boolean logical = false;
                if (caps != null) for (int c : caps)
                    if (c == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) logical = true;
                if (logical) {
                    for (String p : ch.getPhysicalCameraIds()) {
                        CameraCharacteristics pch = cm.getCameraCharacteristics(p);
                        CamInfo pi = new CamInfo();
                        pi.logicalId = id;
                        pi.physicalId = p;
                        pi.key = id + ":" + p;
                        pi.front = ci.front;
                        Integer pso = pch.get(CameraCharacteristics.SENSOR_ORIENTATION);
                        pi.sensorOrientation = pso == null ? ci.sensorOrientation : pso;
                        pi.map = pch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                        pi.label = side + " " + lensDescription(pch) + " (lens " + p + ")";
                        if (pi.map != null) cameras.add(pi);
                    }
                }
            }
        } catch (Exception e) {
            // skip cameras we cannot describe
        }
    }

    /** "26mm" style 35mm-equivalent focal length, which tells wide / ultra-wide / tele apart. */
    private static String lensDescription(CameraCharacteristics ch) {
        float[] f = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF s = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (f == null || f.length == 0 || s == null || s.getWidth() <= 0) return "camera";
        double diag = Math.hypot(s.getWidth(), s.getHeight());
        int eq = (int) Math.round(f[0] * 43.27 / diag);
        String kind = eq < 20 ? "ultra-wide" : eq > 40 ? "tele" : "wide";
        return kind + " " + eq + "mm";
    }

    CamInfo find(String key) {
        for (CamInfo c : cameras) if (c.key.equals(key)) return c;
        return null;
    }

    private static Size chooseSize(StreamConfigurationMap map) {
        Size[] sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
        Size best = null;
        double bestScore = Double.MAX_VALUE;
        for (Size s : sizes) {
            double aspectPenalty = Math.abs((double) s.getWidth() / s.getHeight() - 16.0 / 9.0) * 4;
            double areaPenalty = Math.abs(Math.log((double) s.getWidth() * s.getHeight() / (TARGET_W * TARGET_H)));
            double score = aspectPenalty + areaPenalty;
            if (score < bestScore) { bestScore = score; best = s; }
        }
        return best;
    }

    /** Runs on the camera thread. Reopens (or just closes) the camera to match currentKey / on. */
    private void openCamera() {
        closeCamera();
        final int gen = ++generation;
        error = null;
        CamInfo ci = find(currentKey);
        if (!on || ci == null) {
            if (ci == null && cameras.isEmpty()) error = "No cameras found";
            notifyState();
            return;
        }
        Size size = chooseSize(ci.map);
        streamSize = size.getWidth() + "x" + size.getHeight();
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
                    if (gen == generation) { device = null; fail("Camera disconnected (used by another app?)"); }
                }

                @Override
                public void onError(CameraDevice d, int code) {
                    d.close();
                    if (gen == generation) { device = null; fail("Camera error " + code); }
                }
            }, cam);
        } catch (Exception e) {
            fail("Cannot open camera: " + e.getMessage());
        }
        notifyState();
    }

    private void createSession(CamInfo ci, ImageReader r, int gen) {
        CameraCaptureSession.StateCallback cb = new CameraCaptureSession.StateCallback() {
            @Override
            public void onConfigured(CameraCaptureSession s) {
                if (gen != generation) { s.close(); return; }
                session = s;
                try {
                    CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                    b.addTarget(r.getSurface());
                    b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                    Range<Integer> fps = pickFps(ci);
                    if (fps != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps);
                    s.setRepeatingRequest(b.build(), null, cam);
                } catch (Exception e) {
                    fail("Cannot start capture: " + e.getMessage());
                }
            }

            @Override
            public void onConfigureFailed(CameraCaptureSession s) {
                if (gen == generation) failNoRetry("This camera cannot stream on this phone");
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
            fail("Cannot configure camera: " + e.getMessage());
        }
    }

    private Range<Integer> pickFps(CamInfo ci) {
        try {
            Range<Integer>[] ranges = cm.getCameraCharacteristics(ci.logicalId)
                    .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            Range<Integer> best = null;
            if (ranges != null) for (Range<Integer> rg : ranges) {
                if (rg.getUpper() != 30) continue;
                if (best == null || rg.getLower() > best.getLower()) best = rg;
            }
            return best;
        } catch (Exception e) {
            return null;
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

    private void onImage(ImageReader r, CamInfo ci) {
        Image img;
        try {
            img = r.acquireLatestImage();
        } catch (IllegalStateException e) {
            return;
        }
        if (img == null) return;
        Client c = client;
        Listener l = listener;
        long now = System.currentTimeMillis();
        boolean wantPreview = l != null && now - lastPreviewMs > 90;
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
        if (c != null) c.offerFrame(jpeg, rotation);
        if (wantPreview) {
            lastPreviewMs = now;
            main.post(() -> { if (listener != null) listener.onFrame(jpeg, rotation); });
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
            JSONArray arr = new JSONArray();
            for (CamInfo c : cameras) arr.put(new JSONObject().put("id", c.key).put("label", c.label));
            o.put("cameras", arr);
            o.put("camera", currentKey == null ? JSONObject.NULL : currentKey);
            o.put("on", on);
            o.put("size", streamSize);
            o.put("error", error == null ? JSONObject.NULL : error);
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
                ss.bind(new java.net.InetSocketAddress(TCP_PORT));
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
                s.bind(new java.net.InetSocketAddress(UDP_PORT));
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
                for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (ia.getBroadcast() != null) out.add(ia.getBroadcast());
                }
            }
        } catch (Exception ignored) { }
        return out;
    }

    private static void pause(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    private void onCommand(String json) {
        try {
            JSONObject o = new JSONObject(json);
            String cmd = o.optString("cmd");
            if ("select".equals(cmd)) selectCamera(o.getString("camera"));
            else if ("power".equals(cmd)) setOn(o.getBoolean("on"));
            else if ("hello".equals(cmd)) notifyState();
            else if ("restart".equals(cmd)) cam.post(this::openCamera); // PC watchdog: frames stalled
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
                notifyState();
            }
        }
    }
}
