package com.phonecam.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

public class MainActivity extends Activity implements CamService.Listener {
    private static final int REQ_CAMERA = 1;
    private static final int BG = 0xFF121417, CARD = 0xFF1D2025, TEXT = 0xFFE8EAED, MUTED = 0xFF9AA0A6, ACCENT = 0xFF4CC38A;

    private TextView status, offLabel, errorText, sizeText;
    private ImageView preview;
    private Switch power;
    private RadioGroup cameraGroup;
    private boolean updating;
    private String renderedCameraList = "";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(BG);
        buildUi();
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamService();
        } else {
            String[] perms = Build.VERSION.SDK_INT >= 33
                    ? new String[]{Manifest.permission.CAMERA, Manifest.permission.POST_NOTIFICATIONS}
                    : new String[]{Manifest.permission.CAMERA};
            requestPermissions(perms, REQ_CAMERA);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamService();
        else status.setText("Camera permission is required. Grant it in Settings > Apps > PhoneCam.");
    }

    private void startCamService() {
        Intent i = new Intent(this, CamService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
        status.postDelayed(this::attach, 200);
    }

    private void attach() {
        CamService s = CamService.get();
        if (s == null) { status.postDelayed(this::attach, 200); return; }
        s.setListener(this);
        onStateChanged();
    }

    @Override
    protected void onResume() {
        super.onResume();
        CamService s = CamService.get();
        if (s != null) { s.setListener(this); onStateChanged(); }
    }

    @Override
    protected void onPause() {
        CamService s = CamService.get();
        if (s != null) s.setListener(null);
        super.onPause();
    }

    // ---------- CamService.Listener ----------

    @Override
    public void onStateChanged() {
        CamService s = CamService.get();
        if (s == null) return;
        updating = true;
        String ip = CamService.localIp();
        String conn = s.clientAddr != null ? "Connected to PC " + s.clientAddr : "Waiting for PC…";
        status.setText(conn + "\nPhone address: " + ip + ":" + CamService.TCP_PORT);
        status.setTextColor(s.clientAddr != null ? ACCENT : TEXT);
        power.setChecked(s.on);
        offLabel.setVisibility(s.on ? View.GONE : View.VISIBLE);
        if (!s.on) preview.setImageBitmap(null);
        sizeText.setText(s.on && !s.streamSize.isEmpty() ? "Streaming " + s.streamSize : "");
        errorText.setText(s.error == null ? "" : s.error);
        errorText.setVisibility(s.error == null ? View.GONE : View.VISIBLE);

        StringBuilder sig = new StringBuilder();
        for (CamService.CamInfo c : s.cameras) sig.append(c.key).append('|');
        if (!sig.toString().equals(renderedCameraList)) {
            renderedCameraList = sig.toString();
            cameraGroup.removeAllViews();
            int idx = 0;
            for (CamService.CamInfo c : s.cameras) {
                RadioButton rb = new RadioButton(this);
                rb.setId(1000 + idx++);
                rb.setTag(c.key);
                rb.setText(c.label);
                rb.setTextColor(TEXT);
                rb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                rb.setPadding(dp(8), dp(10), dp(8), dp(10));
                cameraGroup.addView(rb);
            }
        }
        for (int i = 0; i < cameraGroup.getChildCount(); i++) {
            RadioButton rb = (RadioButton) cameraGroup.getChildAt(i);
            if (rb.getTag().equals(s.currentKey)) rb.setChecked(true);
        }
        updating = false;
    }

    @Override
    public void onFrame(byte[] jpeg, int rotation) {
        CamService s = CamService.get();
        if (s == null || !s.on) return;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inSampleSize = 2;
        Bitmap bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
        if (bmp == null) return;
        if (rotation != 0) {
            Matrix m = new Matrix();
            m.postRotate(rotation);
            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, false);
        }
        preview.setImageBitmap(bmp);
    }

    // ---------- UI ----------

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFitsSystemWindows(true);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(20), dp(20), dp(20), dp(24));
        scroll.addView(col);

        TextView title = text("PhoneCam", 26, TEXT);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        col.addView(title);
        status = text("Starting…", 15, TEXT);
        status.setPadding(0, dp(6), 0, dp(16));
        col.addView(status);

        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(Color.BLACK);
        preview = new ImageView(this);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        frame.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        offLabel = text("Camera is off", 16, MUTED);
        offLabel.setGravity(Gravity.CENTER);
        frame.addView(offLabel, new FrameLayout.LayoutParams(-1, -1));
        col.addView(frame, new LinearLayout.LayoutParams(-1, dp(230)));

        sizeText = text("", 13, MUTED);
        sizeText.setPadding(0, dp(6), 0, 0);
        col.addView(sizeText);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundColor(CARD);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.topMargin = dp(16);
        col.addView(card, cardLp);

        power = new Switch(this);
        power.setText("Camera on");
        power.setTextColor(TEXT);
        power.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        power.setOnCheckedChangeListener((v, checked) -> {
            CamService s = CamService.get();
            if (!updating && s != null) s.setOn(checked);
        });
        card.addView(power, new LinearLayout.LayoutParams(-1, dp(48)));

        errorText = text("", 14, 0xFFF28B82);
        errorText.setVisibility(View.GONE);
        card.addView(errorText);

        TextView camHeader = text("Cameras on this phone", 13, MUTED);
        camHeader.setPadding(0, dp(14), 0, dp(4));
        card.addView(camHeader);
        cameraGroup = new RadioGroup(this);
        cameraGroup.setOnCheckedChangeListener((g, id) -> {
            if (updating || id == -1) return;
            View v = g.findViewById(id);
            CamService s = CamService.get();
            if (v != null && s != null) s.selectCamera((String) v.getTag());
        });
        card.addView(cameraGroup);

        TextView help = text("Open PhoneCam on your PC (same Wi-Fi). It finds this phone automatically. "
                + "Video apps on the PC then see a webcam named \"PhoneCam\". "
                + "The switch and camera choice stay in sync with the PC app.", 13, MUTED);
        help.setPadding(0, dp(16), 0, dp(12));
        col.addView(help);

        Button stop = new Button(this);
        stop.setText("Stop server and exit");
        stop.setOnClickListener(v -> {
            stopService(new Intent(this, CamService.class));
            finishAndRemoveTask();
        });
        col.addView(stop, new LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(scroll);
    }

    private TextView text(String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        return t;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
