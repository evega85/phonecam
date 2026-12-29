package io.github.ucslabs.phonecam;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/** Preview on the left, addresses and buttons on the right. */
public final class MainActivity extends Activity implements SurfaceHolder.Callback {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private SurfaceView view;
    private TextView status, addresses;
    private Button toggle, code, flip, turn;
    private View dark;
    private boolean surfaceReady;
    private CamService attached;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        FrameLayout root = new FrameLayout(this);
        LinearLayout row = new LinearLayout(this);
        FrameLayout stage = new FrameLayout(this) {
            /** Keeps the preview 16:9. */
            @Override protected void onMeasure(int ws, int hs) {
                int w = MeasureSpec.getSize(ws), h = MeasureSpec.getSize(hs);
                int pw = Math.min(w, h * 16 / 9), ph = pw * 9 / 16;
                view.setLayoutParams(new LayoutParams(pw, ph, Gravity.CENTER));
                super.onMeasure(ws, hs);
            }
        };
        view = new SurfaceView(this);
        view.getHolder().setFixedSize(1280, 720);
        view.getHolder().addCallback(this);
        stage.addView(view);
        row.addView(stage, new LinearLayout.LayoutParams(0, -1, 1));

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(16), dp(12), dp(16), dp(12));
        status = text(16, Color.WHITE);
        addresses = text(14, 0xffb0bec5);
        addresses.setTextIsSelectable(true);
        toggle = button("Start", v -> { if (CamService.running == null) begin(); else stopService(new Intent(this, CamService.class)); });
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xff00796b);
        g.setCornerRadius(dp(4));
        toggle.setBackground(g);
        Button darken = button("Dark screen", v -> setDark(true));
        code = button("New code", v -> { CamService.newCode(this); refresh(); });
        panel.addView(status);
        panel.addView(toggle, wide());
        panel.addView(addresses, wide());
        flip = button("Front / back", v -> change("switch", 1));
        turn = button("Turn 90°", v -> {
            CamService s = CamService.running;
            if (s != null) change("turn", (s.engine().turn() + 90) % 360);
        });
        panel.addView(pair(flip, turn), wide());
        panel.addView(pair(darken, code), wide());
        ScrollView scroll = new ScrollView(this);
        scroll.addView(panel);
        row.addView(scroll, new LinearLayout.LayoutParams(dp(290), -1));
        root.addView(row, new FrameLayout.LayoutParams(-1, -1));

        dark = new View(this);
        dark.setBackgroundColor(Color.BLACK);
        dark.setVisibility(View.GONE);
        dark.setContentDescription("Dark screen. Tap to go back.");
        dark.setOnClickListener(v -> setDark(false));
        root.addView(dark, new FrameLayout.LayoutParams(-1, -1));
        row.setOnApplyWindowInsetsListener((v, in) -> {
            Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return in;
        });
        setContentView(root);
    }

    private TextView text(int sp, int color) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    private Button button(String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    private LinearLayout pair(Button a, Button b) {
        LinearLayout l = new LinearLayout(this);
        l.addView(a, new LinearLayout.LayoutParams(0, -2, 1));
        l.addView(b, new LinearLayout.LayoutParams(0, -2, 1));
        return l;
    }

    private void change(String key, int value) {
        CamService s = CamService.running;
        if (s != null) s.engine().set(key, String.valueOf(value));
    }

    private LinearLayout.LayoutParams wide() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = dp(8);
        return p;
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private void begin() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(Build.VERSION.SDK_INT >= 33
                    ? new String[]{Manifest.permission.CAMERA, Manifest.permission.POST_NOTIFICATIONS}
                    : new String[]{Manifest.permission.CAMERA}, 1);
            return;
        }
        startForegroundService(new Intent(this, CamService.class));
    }

    @Override public void onRequestPermissionsResult(int r, String[] p, int[] g) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) begin();
        else CamService.startError = "PhoneCam needs the camera permission. Allow it in Android's app settings.";
    }

    /** Black screen at lowest brightness, and no preview, so the phone stays cooler. */
    private void setDark(boolean on) {
        dark.setVisibility(on ? View.VISIBLE : View.GONE);
        WindowManager.LayoutParams p = getWindow().getAttributes();
        p.screenBrightness = on ? 0.01f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(p);
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) {
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            if (on) c.hide(WindowInsets.Type.systemBars()); else c.show(WindowInsets.Type.systemBars());
        }
        attached = null;
        refresh();
    }

    private void refresh() {
        CamService s = CamService.running;
        boolean on = s != null;
        if (s != attached) {
            attached = s;
            if (on) s.engine().setPreview(surfaceReady && dark.getVisibility() != View.VISIBLE ? view.getHolder().getSurface() : null);
        }
        if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        toggle.setText(on ? "Stop" : "Start");
        code.setEnabled(!on);
        flip.setEnabled(on);
        turn.setEnabled(on);
        String line = CamService.startError != null ? CamService.startError : "Camera is off";
        if (on) {
            try {
                JSONObject o = new JSONObject(s.state());
                int n = o.getInt("viewers");
                line = !o.isNull("error") ? o.getString("error")
                        : (n == 0 ? "On, nobody watching" : n == 1 ? "On, 1 viewer" : "On, " + n + " viewers")
                        + "\n" + o.getInt("height") + "p, " + o.getInt("measuredFps") + " fps, " + o.getDouble("temperature") + " °C"
                        + (o.getInt("turn") == 0 ? "" : "\nVideo turned " + o.getInt("turn") + "°")
                        + (o.getBoolean("mirror") ? "\nVideo mirrored" : "");
            } catch (JSONException e) { line = "On"; }
        }
        set(status, line);
        String c = CamService.code(this);
        List<String> ips = Net.addresses();
        String ip = ips.isEmpty() ? null : ips.get(0);
        set(addresses, (ip == null ? "No Wi-Fi. USB still works.\nCode: " + c
                : "Video (OBS, VLC):\nrtsp://" + ip + ":" + CamService.VIDEO_PORT + "/" + c
                + "\n\nControls (browser):\nhttp://" + ip + ":" + CamService.CONTROL_PORT + "/" + c + "/")
                + (on ? "" : "\n\nHold the phone sideways, as this text reads."));
    }

    private static void set(TextView t, String s) { if (!s.contentEquals(t.getText())) t.setText(s); }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            refresh();
            ui.postDelayed(this, 1000);
        }
    };

    @Override protected void onStart() { super.onStart(); ui.post(tick); }

    @Override protected void onStop() { super.onStop(); ui.removeCallbacks(tick); }

    @Override public void surfaceCreated(SurfaceHolder h) { }

    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int ht) {
        if (w != 1280 || ht != 720) return; // the camera needs exactly this size
        surfaceReady = true;
        attached = null;
        refresh();
    }

    @Override public void surfaceDestroyed(SurfaceHolder h) {
        surfaceReady = false;
        attached = null;
        CamService s = CamService.running;
        if (s != null) s.engine().setPreview(null);
    }
}
