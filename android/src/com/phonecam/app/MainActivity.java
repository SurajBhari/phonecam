package com.phonecam.app;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity implements CamService.Listener {
    private static final int REQ_CAMERA = 1;
    // tokens, shared with the PC app
    static final int BG = 0xFF1A1D21, PANEL = 0xFF23272D, RAISED = 0xFF2C3138, LINE = 0xFF343A42,
            TEXT = 0xFFECEEF0, MUTED = 0xFF8B939C, MINT = 0xFF4CC38A, ON_MINT = 0xFF0E2A1D, TALLY = 0xFFE5484D;
    private static final String[] TABS = {"Exposure", "Focus", "Color", "Light", "Video"};

    private Typeface sans, sansMedium, readout;
    private TextView statusText, addressText, tallyChip, sizeChip, focusChip, offText, errorText, versionText;
    private View statusDot;
    private ImageView preview;
    private FocusRing focusRing;
    private PowerButton power;
    private LinearLayout lensRow, tabRow, panel, updateCard;
    private TextView updateTitle, updateButton;
    private ProgressBar updateProgress;
    private int tab = 0;
    private String panelSignature = "", lensSignature = "";
    private boolean dragging;
    private final List<Runnable> panelRefreshers = new ArrayList<>();

    private HandlerThread decodeThread;
    private Handler decoder;
    private volatile boolean decoding;
    private int shownRotation;
    private int shownW, shownH;

    private Updater.Release pendingRelease;
    private File downloadedApk;
    private static boolean checkedThisLaunch;

    // ---------- lifecycle ----------

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        sans = Typeface.create("sans-serif", Typeface.NORMAL);
        sansMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        readout = Typeface.create("sans-serif-condensed", Typeface.NORMAL);
        decodeThread = new HandlerThread("preview");
        decodeThread.start();
        decoder = new Handler(decodeThread.getLooper());
        buildUi();
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamService();
        } else {
            String[] perms = Build.VERSION.SDK_INT >= 33
                    ? new String[]{Manifest.permission.CAMERA, Manifest.permission.POST_NOTIFICATIONS}
                    : new String[]{Manifest.permission.CAMERA};
            requestPermissions(perms, REQ_CAMERA);
        }
        if (!checkedThisLaunch) { checkedThisLaunch = true; checkForUpdate(false); }
        handleInstallIntent(getIntent());
    }

    @Override
    protected void onDestroy() {
        decodeThread.quitSafely();
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleInstallIntent(intent);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamService();
        else statusText.setText("Allow camera access in Settings › Apps › PhoneCam");
    }

    private void startCamService() {
        Intent i = new Intent(this, CamService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
        statusText.postDelayed(this::attach, 200);
    }

    private void attach() {
        CamService s = CamService.get();
        if (s == null) { statusText.postDelayed(this::attach, 200); return; }
        s.setListener(this);
        onStateChanged();
    }

    @Override
    protected void onResume() {
        super.onResume();
        CamService s = CamService.get();
        if (s != null) { s.setListener(this); onStateChanged(); }
        // came back from the "install unknown apps" settings page
        if (downloadedApk != null && canInstall()) installDownloaded();
    }

    @Override
    protected void onPause() {
        CamService s = CamService.get();
        if (s != null) s.setListener(null);
        super.onPause();
    }

    // ---------- service callbacks ----------

    @Override
    public void onFrame(byte[] jpeg, int streamRotation) {
        if (decoding) return; // drop frames while the previous one is still decoding
        CamService s = CamService.get();
        CamService.CamInfo ci = s == null ? null : s.find(s.currentKey);
        if (ci == null) return;
        // The UI is portrait-locked like a camera app: rotate by the sensor only, so the preview
        // always matches what is in front of the phone.
        final int rotation = ci.sensorOrientation;
        decoding = true;
        decoder.post(() -> {
            try {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inSampleSize = 2;
                Bitmap bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
                if (bmp == null) return;
                if (rotation != 0) {
                    Matrix m = new Matrix();
                    m.postRotate(rotation);
                    bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
                }
                final Bitmap out = bmp;
                preview.post(() -> {
                    CamService cs = CamService.get();
                    if (cs == null || !cs.on) return;
                    shownRotation = rotation;
                    shownW = out.getWidth();
                    shownH = out.getHeight();
                    preview.setImageBitmap(out);
                });
            } finally {
                decoding = false;
            }
        });
    }

    @Override
    public void onStateChanged() {
        CamService s = CamService.get();
        if (s == null) return;
        boolean connected = s.clientAddr != null;
        statusText.setText(connected ? "Connected to " + s.clientAddr : "Waiting for your PC");
        statusDot.setBackground(round(connected ? MINT : MUTED, 4));
        String ip = CamService.localIp();
        addressText.setText(ip == null ? "Connect to Wi-Fi so your PC can find this phone"
                : "Open PhoneCam on a PC on the same Wi-Fi. This phone is " + ip);
        power.setOn(s.on);
        offText.setVisibility(s.on ? View.GONE : View.VISIBLE);
        if (!s.on) { preview.setImageBitmap(null); focusChip.setVisibility(View.GONE); }
        tallyChip.setVisibility(connected && s.on && s.onAir ? View.VISIBLE : View.GONE);
        sizeChip.setText(s.streamSize);
        sizeChip.setVisibility(s.on && !s.streamSize.isEmpty() ? View.VISIBLE : View.GONE);
        boolean pointFocus = "point".equals(s.settings.focus) && s.on;
        focusChip.setVisibility(pointFocus ? View.VISIBLE : View.GONE);
        errorText.setText(s.error == null ? "" : s.error);
        errorText.setVisibility(s.error == null ? View.GONE : View.VISIBLE);
        renderLenses(s);
        renderPanel(s);
    }

    // ---------- UI construction ----------

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFitsSystemWindows(true);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(18), dp(14), dp(18), dp(28));
        scroll.addView(col);

        // header
        LinearLayout header = row();
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.mipmap.ic_launcher);
        header.addView(logo, new LinearLayout.LayoutParams(dp(30), dp(30)));
        TextView title = text("PhoneCam", 20, TEXT, sansMedium);
        title.setPadding(dp(10), 0, 0, 0);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout pill = row();
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(dp(10), dp(6), dp(12), dp(6));
        pill.setBackground(round(PANEL, 16));
        statusDot = new View(this);
        statusDot.setBackground(round(MUTED, 4));
        pill.addView(statusDot, new LinearLayout.LayoutParams(dp(8), dp(8)));
        statusText = text("Starting…", 13, TEXT, sans);
        statusText.setPadding(dp(8), 0, 0, 0);
        pill.addView(statusText);
        header.addView(pill);
        col.addView(header);

        updateCard = new LinearLayout(this);
        updateCard.setOrientation(LinearLayout.VERTICAL);
        updateCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        updateCard.setBackground(round(PANEL, 16));
        updateCard.setVisibility(View.GONE);
        LinearLayout ur = row();
        ur.setGravity(Gravity.CENTER_VERTICAL);
        updateTitle = text("", 15, TEXT, sansMedium);
        ur.addView(updateTitle, new LinearLayout.LayoutParams(0, -2, 1));
        updateButton = pillButton("Update", true);
        updateButton.setOnClickListener(v -> startUpdate());
        ur.addView(updateButton);
        updateCard.addView(ur);
        updateProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        updateProgress.setProgressTintList(ColorStateList.valueOf(MINT));
        updateProgress.setProgressBackgroundTintList(ColorStateList.valueOf(LINE));
        updateProgress.setVisibility(View.GONE);
        LinearLayout.LayoutParams upl = new LinearLayout.LayoutParams(-1, dp(6));
        upl.topMargin = dp(10);
        updateCard.addView(updateProgress, upl);
        col.addView(updateCard, margins(-1, -2, 0, 14, 0, 0));

        // preview: the hero
        FrameLayout frame = new FrameLayout(this);
        frame.setBackground(round(Color.BLACK, 22));
        frame.setClipToOutline(true);
        frame.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(22)); }
        });
        preview = new ImageView(this);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        frame.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        focusRing = new FocusRing(this);
        frame.addView(focusRing, new FrameLayout.LayoutParams(dp(76), dp(76)));
        offText = text("Camera is off", 16, MUTED, sans);
        offText.setGravity(Gravity.CENTER);
        frame.addView(offText, new FrameLayout.LayoutParams(-1, -1));
        tallyChip = chipLabel("On air", TALLY, Color.WHITE);
        frame.addView(tallyChip, framePos(Gravity.TOP | Gravity.START));
        sizeChip = chipLabel("", 0x99000000, TEXT);
        sizeChip.setTypeface(readout);
        frame.addView(sizeChip, framePos(Gravity.TOP | Gravity.END));
        focusChip = chipLabel("Focus locked · Tap to reset", 0xCC000000, TEXT);
        focusChip.setOnClickListener(v -> { CamService s = CamService.get(); if (s != null) s.resetFocus(); });
        frame.addView(focusChip, framePos(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
        preview.setOnTouchListener((v, e) -> {
            if (e.getAction() == MotionEvent.ACTION_UP) tapToFocus(e.getX(), e.getY());
            return true;
        });
        int screenH = getResources().getDisplayMetrics().heightPixels;
        col.addView(frame, margins(-1, Math.round(screenH * 0.46f), 0, 14, 0, 0));

        errorText = text("", 13, 0xFFFF9592, sans);
        errorText.setVisibility(View.GONE);
        col.addView(errorText, margins(-1, -2, 0, 10, 0, 0));

        // power + lenses
        LinearLayout controls = row();
        controls.setGravity(Gravity.CENTER_VERTICAL);
        power = new PowerButton(this);
        power.setOnClickListener(v -> { CamService s = CamService.get(); if (s != null) s.setOn(!s.on); });
        power.setContentDescription("Turn camera on or off");
        controls.addView(power, new LinearLayout.LayoutParams(dp(56), dp(56)));
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        lensRow = row();
        lensRow.setPadding(dp(12), 0, 0, 0);
        hs.addView(lensRow);
        controls.addView(hs, new LinearLayout.LayoutParams(0, -2, 1));
        col.addView(controls, margins(-1, -2, 0, 16, 0, 0));

        // tabs + panel
        tabRow = row();
        tabRow.setBackground(round(PANEL, 14));
        tabRow.setPadding(dp(4), dp(4), dp(4), dp(4));
        for (int i = 0; i < TABS.length; i++) {
            final int idx = i;
            TextView t = text(TABS[i], 13, MUTED, sansMedium);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, dp(9), 0, dp(9));
            t.setOnClickListener(v -> { tab = idx; panelSignature = ""; styleTabs(); onStateChanged(); });
            tabRow.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        }
        styleTabs();
        col.addView(tabRow, margins(-1, -2, 0, 18, 0, 0));
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(4), dp(8), dp(4), 0);
        col.addView(panel, new LinearLayout.LayoutParams(-1, -2));

        // footer
        View rule = new View(this);
        rule.setBackgroundColor(LINE);
        col.addView(rule, margins(-1, 1, 0, 22, 0, 0));
        addressText = text("", 13, MUTED, sans);
        col.addView(addressText, margins(-1, -2, 0, 14, 0, 0));
        LinearLayout foot = row();
        foot.setGravity(Gravity.CENTER_VERTICAL);
        versionText = text("Version " + BuildConfigVersion.name(this), 13, MUTED, sans);
        foot.addView(versionText, new LinearLayout.LayoutParams(0, -2, 1));
        TextView check = text("Check for updates", 13, MINT, sansMedium);
        check.setPadding(dp(8), dp(10), dp(8), dp(10));
        check.setOnClickListener(v -> checkForUpdate(true));
        foot.addView(check);
        col.addView(foot, margins(-1, -2, 0, 6, 0, 0));
        TextView stop = text("Stop PhoneCam", 13, MUTED, sansMedium);
        stop.setPadding(0, dp(10), 0, dp(10));
        stop.setOnClickListener(v -> { stopService(new Intent(this, CamService.class)); finishAndRemoveTask(); });
        col.addView(stop);

        setContentView(scroll);
    }

    private void styleTabs() {
        for (int i = 0; i < tabRow.getChildCount(); i++) {
            TextView t = (TextView) tabRow.getChildAt(i);
            t.setTextColor(i == tab ? TEXT : MUTED);
            t.setBackground(i == tab ? round(RAISED, 10) : null);
        }
    }

    private void renderLenses(CamService s) {
        StringBuilder sig = new StringBuilder(String.valueOf(s.currentKey));
        for (CamService.CamInfo c : s.cameras) sig.append('|').append(c.key);
        if (sig.toString().equals(lensSignature)) return;
        lensSignature = sig.toString();
        lensRow.removeAllViews();
        for (CamService.CamInfo c : s.cameras) {
            boolean sel = c.key.equals(s.currentKey);
            TextView chip = text(c.shortLabel, 14, sel ? ON_MINT : TEXT, readout);
            chip.setPadding(dp(14), dp(10), dp(14), dp(10));
            chip.setBackground(sel ? round(MINT, 20) : stroke(LINE, 20));
            chip.setContentDescription(c.label);
            chip.setOnClickListener(v -> s.selectCamera(c.key));
            lensRow.addView(chip, margins(-2, -2, 0, 0, 8, 0));
        }
    }

    // ---------- control panel ----------

    private void renderPanel(CamService s) {
        JSONObject caps = s.caps;
        CamSettings st = s.settings;
        String sig = tab + caps.toString() + st.manualExposure + st.focus.equals("manual") + s.on;
        if (!sig.equals(panelSignature)) {
            panelSignature = sig;
            panel.removeAllViews();
            panelRefreshers.clear();
            switch (tab) {
                case 0: buildExposure(s, caps); break;
                case 1: buildFocus(s, caps); break;
                case 2: buildColor(s, caps); break;
                case 3: buildLight(s, caps); break;
                default: buildVideo(s, caps); break;
            }
        }
        if (!dragging) for (Runnable r : panelRefreshers) r.run();
    }

    private void buildExposure(CamService s, JSONObject caps) {
        JSONArray iso = caps.optJSONArray("iso"), sh = caps.optJSONArray("shutter"), ae = caps.optJSONArray("ae_comp");
        if (iso != null && sh != null) {
            segmented("Mode", new String[]{"Auto", "Manual"}, new String[]{"auto", "manual"},
                    () -> s.settings.manualExposure ? "manual" : "auto", v -> s.setSetting("exposure", v));
        }
        if (s.settings.manualExposure && iso != null && sh != null) {
            final double lo = iso.optDouble(0), hi = iso.optDouble(1);
            slider("ISO", p -> String.valueOf(Math.round(logScale(lo, hi, p))),
                    () -> invLog(lo, hi, s.settings.iso), p -> s.setSetting("iso", (int) Math.round(logScale(lo, hi, p))));
            final double slo = sh.optDouble(0), shi = sh.optDouble(1);
            slider("Shutter", p -> shutterText((long) logScale(slo, shi, p)),
                    () -> invLog(slo, shi, s.settings.shutterNs), p -> s.setSetting("shutter_ns", (long) logScale(slo, shi, p)));
            hint("Longer shutter times brighten the picture but lower the frame rate.");
        } else if (ae != null) {
            final int lo = ae.optInt(0), hi = ae.optInt(1);
            final double step = ae.optDouble(2);
            slider("Brightness", p -> evText(Math.round(lo + p * (hi - lo)) * step),
                    () -> (s.settings.aeComp - lo) / (double) (hi - lo), p -> s.setSetting("ae_comp", (int) Math.round(lo + p * (hi - lo))));
            toggle("Lock exposure", "Keeps brightness steady when people move in and out of frame",
                    () -> s.settings.aeLock, v -> s.setSetting("ae_lock", v));
        } else {
            hint("This camera manages exposure automatically.");
        }
    }

    private void buildFocus(CamService s, JSONObject caps) {
        double min = caps.optDouble("focus_min", 0);
        if (min <= 0) { hint("This lens has fixed focus."); return; }
        segmented("Mode", new String[]{"Auto", "Manual"}, new String[]{"auto", "manual"},
                () -> "manual".equals(s.settings.focus) ? "manual" : "auto", v -> s.setSetting("focus", v));
        if ("manual".equals(s.settings.focus)) {
            slider("Distance", p -> distanceText(min * (1 - p)),
                    () -> 1 - s.settings.focusDistance / min, p -> s.setSetting("focus_distance", min * (1 - p)));
        } else if (caps.optBoolean("tap")) {
            hint("Tap the preview here, or click it on your PC, to focus on someone. Tap the chip on the preview to go back to auto.");
        }
    }

    private void buildColor(CamService s, JSONObject caps) {
        JSONArray awb = caps.optJSONArray("awb");
        if (awb == null || awb.length() <= 1) { hint("This camera sets white balance automatically."); return; }
        String[] values = new String[awb.length()], labels = new String[awb.length()];
        for (int i = 0; i < awb.length(); i++) {
            values[i] = awb.optString(i);
            labels[i] = awbLabel(values[i]);
        }
        chips("White balance", labels, values, () -> s.settings.awb, v -> s.setSetting("awb", v));
    }

    private void buildLight(CamService s, JSONObject caps) {
        if (caps.optBoolean("torch"))
            toggle("Torch", "Lights up your face using the phone's flash", () -> s.settings.torch, v -> s.setSetting("torch", v));
        if (caps.optBoolean("low_light"))
            toggle("Low-light mode", "Lets the frame rate drop so dim rooms look brighter", () -> s.settings.lowLight, v -> s.setSetting("low_light", v));
        JSONArray ab = caps.optJSONArray("antiband");
        if (ab != null && ab.length() > 1) {
            String[] values = new String[ab.length()], labels = new String[ab.length()];
            for (int i = 0; i < ab.length(); i++) {
                values[i] = ab.optString(i);
                labels[i] = values[i].equals("50hz") ? "50 Hz" : values[i].equals("60hz") ? "60 Hz" : cap(values[i]);
            }
            segmented("Anti-flicker", labels, values, () -> s.settings.antiband, v -> s.setSetting("antiband", v));
            hint("Match your mains frequency if room lights cause stripes: 50 Hz in most of the world, 60 Hz in the Americas.");
        }
    }

    private void buildVideo(CamService s, JSONObject caps) {
        JSONArray res = caps.optJSONArray("res");
        if (res != null && res.length() > 1)
            segmented("Resolution", new String[]{"720p", "1080p"}, new String[]{"720p", "1080p"}, () -> s.settings.res, v -> s.setSetting("res", v));
        JSONArray z = caps.optJSONArray("zoom");
        if (z != null && z.optDouble(1) > z.optDouble(0) + 0.01) {
            final double lo = z.optDouble(0), hi = Math.min(z.optDouble(1), 10);
            slider("Zoom", p -> String.format(Locale.US, "%.1f×", lo + p * (hi - lo)),
                    () -> (s.settings.zoom - lo) / (hi - lo), p -> s.setSetting("zoom", lo + p * (hi - lo)));
        }
        if (caps.optBoolean("stab"))
            toggle("Stabilization", "Smooths out hand shake. Crops the picture slightly", () -> s.settings.stabilization, v -> s.setSetting("stab", v));
    }

    // ---------- control widgets ----------

    interface Getter<T> { T get(); }
    interface Setter<T> { void set(T v); }
    interface Fmt { String of(double p); }

    private void slider(String label, Fmt fmt, Getter<Double> get, Setter<Double> set) {
        LinearLayout top = row();
        top.setGravity(Gravity.BOTTOM);
        top.addView(text(label, 14, MUTED, sans), new LinearLayout.LayoutParams(0, -2, 1));
        TextView value = text("", 22, TEXT, readout);
        top.addView(value);
        panel.addView(top, margins(-1, -2, 0, 14, 0, 0));
        SeekBar bar = new SeekBar(this);
        bar.setMax(1000);
        bar.setProgressTintList(ColorStateList.valueOf(MINT));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(LINE));
        bar.setThumbTintList(ColorStateList.valueOf(TEXT));
        bar.setPadding(dp(8), dp(10), dp(8), dp(6));
        final long[] lastSent = {0};
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                double p = progress / 1000.0;
                value.setText(fmt.of(p));
                long now = System.currentTimeMillis();
                if (fromUser && now - lastSent[0] > 60) { lastSent[0] = now; set.set(p); }
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) { dragging = true; }

            @Override
            public void onStopTrackingTouch(SeekBar sb) { dragging = false; set.set(sb.getProgress() / 1000.0); }
        });
        panel.addView(bar, new LinearLayout.LayoutParams(-1, -2));
        panelRefreshers.add(() -> {
            double p = Math.max(0, Math.min(1, get.get()));
            bar.setProgress((int) Math.round(p * 1000));
            value.setText(fmt.of(p));
        });
    }

    private void toggle(String label, String sub, Getter<Boolean> get, Setter<Boolean> set) {
        LinearLayout r = row();
        r.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(text(label, 15, TEXT, sans));
        TextView s = text(sub, 13, MUTED, sans);
        s.setPadding(0, dp(2), dp(12), 0);
        texts.addView(s);
        r.addView(texts, new LinearLayout.LayoutParams(0, -2, 1));
        Switch sw = new Switch(this);
        sw.setThumbTintList(new ColorStateList(new int[][]{{android.R.attr.state_checked}, {}}, new int[]{MINT, 0xFFB5BAC0}));
        sw.setTrackTintList(new ColorStateList(new int[][]{{android.R.attr.state_checked}, {}}, new int[]{0x664CC38A, LINE}));
        final boolean[] syncing = {false};
        sw.setOnCheckedChangeListener((v, c) -> { if (!syncing[0]) set.set(c); });
        r.addView(sw);
        r.setOnClickListener(v -> sw.toggle());
        panel.addView(r, margins(-1, -2, 0, 16, 0, 0));
        panelRefreshers.add(() -> { syncing[0] = true; sw.setChecked(get.get()); syncing[0] = false; });
    }

    private void segmented(String label, String[] labels, String[] values, Getter<String> get, Setter<String> set) {
        panel.addView(text(label, 14, MUTED, sans), margins(-1, -2, 0, 14, 0, 8));
        LinearLayout seg = row();
        seg.setBackground(stroke(LINE, 12));
        seg.setPadding(dp(3), dp(3), dp(3), dp(3));
        List<TextView> items = new ArrayList<>();
        for (int i = 0; i < labels.length; i++) {
            final String v = values[i];
            TextView t = text(labels[i], 14, MUTED, sansMedium);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, dp(9), 0, dp(9));
            t.setOnClickListener(x -> set.set(v));
            seg.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
            items.add(t);
        }
        panel.addView(seg, new LinearLayout.LayoutParams(-1, -2));
        panelRefreshers.add(() -> {
            String cur = get.get();
            for (int i = 0; i < items.size(); i++) {
                boolean sel = values[i].equals(cur);
                items.get(i).setTextColor(sel ? ON_MINT : MUTED);
                items.get(i).setBackground(sel ? round(MINT, 9) : null);
            }
        });
    }

    private void chips(String label, String[] labels, String[] values, Getter<String> get, Setter<String> set) {
        panel.addView(text(label, 14, MUTED, sans), margins(-1, -2, 0, 14, 0, 8));
        FlowLayout flow = new FlowLayout(this, dp(8));
        List<TextView> items = new ArrayList<>();
        for (int i = 0; i < labels.length; i++) {
            final String v = values[i];
            TextView t = text(labels[i], 14, TEXT, sans);
            t.setPadding(dp(14), dp(9), dp(14), dp(9));
            t.setOnClickListener(x -> set.set(v));
            flow.addView(t);
            items.add(t);
        }
        panel.addView(flow, new LinearLayout.LayoutParams(-1, -2));
        panelRefreshers.add(() -> {
            String cur = get.get();
            for (int i = 0; i < items.size(); i++) {
                boolean sel = values[i].equals(cur);
                items.get(i).setTextColor(sel ? ON_MINT : TEXT);
                items.get(i).setBackground(sel ? round(MINT, 18) : stroke(LINE, 18));
            }
        });
    }

    private void hint(String s) {
        TextView t = text(s, 13, MUTED, sans);
        t.setLineSpacing(0, 1.2f);
        panel.addView(t, margins(-1, -2, 0, 14, 0, 0));
    }

    // ---------- tap to focus ----------

    private void tapToFocus(float vx, float vy) {
        CamService s = CamService.get();
        if (s == null || !s.on || shownW == 0) return;
        int vw = preview.getWidth(), vh = preview.getHeight();
        float scale = Math.min(vw / (float) shownW, vh / (float) shownH);
        float dw = shownW * scale, dh = shownH * scale, left = (vw - dw) / 2, top = (vh - dh) / 2;
        float u = (vx - left) / dw, v = (vy - top) / dh;
        if (u < 0 || u > 1 || v < 0 || v > 1) return;
        float[] raw = unrotate(u, v, shownRotation);
        s.focusAt(raw[0], raw[1]);
        focusRing.show(vx, vy);
    }

    /** (u, v) in an image rotated clockwise by `rot` back to the camera's own image coordinates. */
    static float[] unrotate(float u, float v, int rot) {
        switch (rot) {
            case 90: return new float[]{v, 1 - u};
            case 180: return new float[]{1 - u, 1 - v};
            case 270: return new float[]{1 - v, u};
            default: return new float[]{u, v};
        }
    }

    // ---------- updates ----------

    private void checkForUpdate(boolean manual) {
        if (manual) versionText.setText("Checking for updates…");
        new Thread(() -> {
            String current = BuildConfigVersion.name(this);
            try {
                Updater.Release r = Updater.checkNewer(current);
                runOnUiThread(() -> {
                    versionText.setText("Version " + current + (manual && r == null ? " · up to date" : ""));
                    if (r != null) showUpdate(r);
                });
            } catch (Exception e) {
                if (manual) runOnUiThread(() -> versionText.setText("Version " + current + " · couldn't check for updates"));
            }
        }).start();
    }

    private void showUpdate(Updater.Release r) {
        pendingRelease = r;
        updateTitle.setText("PhoneCam " + r.version + " is available");
        updateButton.setText("Update");
        updateButton.setEnabled(true);
        updateProgress.setVisibility(View.GONE);
        updateCard.setVisibility(View.VISIBLE);
    }

    private void startUpdate() {
        Updater.Release r = pendingRelease;
        if (r == null) return;
        updateButton.setEnabled(false);
        updateButton.setText("Downloading");
        updateProgress.setVisibility(View.VISIBLE);
        updateProgress.setMax(1000);
        new Thread(() -> {
            try {
                File f = Updater.download(this, r, (done, total) -> runOnUiThread(() ->
                        updateProgress.setProgress(total > 0 ? (int) (done * 1000 / total) : 0)));
                runOnUiThread(() -> { downloadedApk = f; installDownloaded(); });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    updateTitle.setText("Download failed. Check your connection and try again.");
                    updateButton.setText("Retry");
                    updateButton.setEnabled(true);
                });
            }
        }).start();
    }

    private boolean canInstall() {
        return Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls();
    }

    private void installDownloaded() {
        if (!canInstall()) {
            updateTitle.setText("Allow PhoneCam to install updates, then come back");
            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
            return;
        }
        File f = downloadedApk;
        downloadedApk = null;
        try {
            updateButton.setText("Installing");
            Updater.install(this, f);
        } catch (Exception e) {
            updateTitle.setText("Couldn't start the installer: " + e.getMessage());
            updateButton.setText("Retry");
            updateButton.setEnabled(true);
        }
    }

    private void handleInstallIntent(Intent intent) {
        if (intent == null || !Updater.ACTION_INSTALL_STATUS.equals(intent.getAction())) return;
        // This activity is exported: only trust status intents carrying the secret from our own PendingIntent.
        if (!Updater.TOKEN.equals(intent.getStringExtra(Updater.EXTRA_TOKEN))) return;
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null && isSystemInstaller(confirm)) {
                confirm.removeFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                startActivity(confirm);
            }
        } else if (status != PackageInstaller.STATUS_SUCCESS) {
            updateCard.setVisibility(View.VISIBLE);
            String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            updateTitle.setText("Update was not installed" + (msg != null ? ": " + msg : ""));
            updateButton.setText("Retry");
            updateButton.setEnabled(true);
        }
    }

    /** The confirmation screen must belong to a system app (the platform package installer). */
    private boolean isSystemInstaller(Intent i) {
        android.content.pm.ResolveInfo ri = getPackageManager().resolveActivity(i, 0);
        if (ri == null || ri.activityInfo == null) return false;
        android.content.pm.ApplicationInfo ai = ri.activityInfo.applicationInfo;
        return (ai.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0;
    }

    // ---------- formatting ----------

    static double logScale(double lo, double hi, double p) { return lo * Math.pow(hi / lo, p); }

    static double invLog(double lo, double hi, double v) { return Math.log(v / lo) / Math.log(hi / lo); }

    static String shutterText(long ns) {
        double s = ns / 1e9;
        if (s >= 0.3) return String.format(Locale.US, "%.1f s", s);
        return "1/" + Math.round(1 / s) + " s";
    }

    static String evText(double ev) {
        if (Math.abs(ev) < 0.05) return "0 EV";
        return String.format(Locale.US, "%+.1f EV", ev);
    }

    static String distanceText(double diopters) {
        if (diopters < 0.05) return "∞";
        double m = 1 / diopters;
        return m < 1 ? Math.round(m * 100) + " cm" : String.format(Locale.US, "%.1f m", m);
    }

    static String awbLabel(String v) {
        switch (v) {
            case "warm-fluorescent": return "Warm fluorescent";
            case "incandescent": return "Tungsten";
            default: return cap(v);
        }
    }

    static String cap(String s) { return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1); }

    // ---------- view helpers ----------

    private TextView text(String s, int sp, int color, Typeface tf) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(tf);
        return t;
    }

    private TextView chipLabel(String s, int bg, int fg) {
        TextView t = text(s, 12, fg, sansMedium);
        t.setPadding(dp(10), dp(5), dp(10), dp(5));
        t.setBackground(round(bg, 12));
        t.setVisibility(View.GONE);
        return t;
    }

    private TextView pillButton(String s, boolean primary) {
        TextView t = text(s, 14, primary ? ON_MINT : TEXT, sansMedium);
        t.setPadding(dp(16), dp(8), dp(16), dp(8));
        t.setBackground(primary ? round(MINT, 18) : stroke(LINE, 18));
        return t;
    }

    private FrameLayout.LayoutParams framePos(int gravity) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, gravity);
        lp.setMargins(dp(12), dp(12), dp(12), dp(12));
        return lp;
    }

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        return l;
    }

    private LinearLayout.LayoutParams margins(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.setMargins(dp(l), dp(t), dp(r), dp(b));
        return lp;
    }

    private GradientDrawable round(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private GradientDrawable stroke(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(Color.TRANSPARENT);
        d.setStroke(dp(1), color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    // ---------- small custom views ----------

    /** Round power button: filled mint when the camera is on, outlined when off. */
    static class PowerButton extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), glyph = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean on;

        PowerButton(Context c) {
            super(c);
            glyph.setStyle(Paint.Style.STROKE);
            glyph.setStrokeCap(Paint.Cap.ROUND);
            setClickable(true);
        }

        void setOn(boolean v) { if (on != v) { on = v; invalidate(); } }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), r = Math.min(w, h) / 2f, d = getResources().getDisplayMetrics().density;
            fill.setStyle(on ? Paint.Style.FILL : Paint.Style.STROKE);
            fill.setStrokeWidth(1.5f * d);
            fill.setColor(on ? MINT : LINE);
            c.drawCircle(w / 2, h / 2, r - d, fill);
            glyph.setColor(on ? ON_MINT : TEXT);
            glyph.setStrokeWidth(2.2f * d);
            float gr = r * 0.36f;
            c.drawArc(new RectF(w / 2 - gr, h / 2 - gr, w / 2 + gr, h / 2 + gr), -60, 300, false, glyph);
            c.drawLine(w / 2, h / 2 - gr * 1.25f, w / 2, h / 2 - gr * 0.25f, glyph);
        }
    }

    /** The square-ish focus marker that appears where you tap. */
    static class FocusRing extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        FocusRing(Context c) {
            super(c);
            p.setStyle(Paint.Style.STROKE);
            p.setColor(0xFFFFD27A);
            p.setStrokeWidth(2 * c.getResources().getDisplayMetrics().density);
            setAlpha(0f);
        }

        void show(float x, float y) {
            setX(x - getWidth() / 2f);
            setY(y - getHeight() / 2f);
            animate().cancel();
            setScaleX(1.35f);
            setScaleY(1.35f);
            setAlpha(1f);
            animate().scaleX(1f).scaleY(1f).setDuration(220)
                    .withEndAction(() -> animate().alpha(0f).setStartDelay(900).setDuration(400)).start();
        }

        @Override
        protected void onDraw(Canvas c) {
            float in = p.getStrokeWidth();
            c.drawRoundRect(new RectF(in, in, getWidth() - in, getHeight() - in), getWidth() * 0.18f, getWidth() * 0.18f, p);
        }
    }

    /** Wraps children onto new lines (for white-balance chips). */
    static class FlowLayout extends ViewGroup {
        private final int gap;

        FlowLayout(Context c, int gap) { super(c); this.gap = gap; }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            int maxW = MeasureSpec.getSize(wSpec), x = 0, y = 0, rowH = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View ch = getChildAt(i);
                ch.measure(MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST), MeasureSpec.UNSPECIFIED);
                if (x > 0 && x + ch.getMeasuredWidth() > maxW) { x = 0; y += rowH + gap; rowH = 0; }
                x += ch.getMeasuredWidth() + gap;
                rowH = Math.max(rowH, ch.getMeasuredHeight());
            }
            setMeasuredDimension(maxW, y + rowH);
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int maxW = r - l, x = 0, y = 0, rowH = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View ch = getChildAt(i);
                int w = ch.getMeasuredWidth(), h = ch.getMeasuredHeight();
                if (x > 0 && x + w > maxW) { x = 0; y += rowH + gap; rowH = 0; }
                ch.layout(x, y, x + w, y + h);
                x += w + gap;
                rowH = Math.max(rowH, h);
            }
        }
    }
}
