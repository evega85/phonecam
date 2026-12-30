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
import android.view.OrientationEventListener;
import android.view.ScaleGestureDetector;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Laid out like a camera app: the screen itself never turns (so the preview is always right), the buttons and the
 * text turn to face whoever holds the phone.
 */
public final class MainActivity extends Activity implements SurfaceHolder.Callback {
    private static final float[] ZOOMS = {0.5f, 1, 2, 5};

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<View> turning = new ArrayList<>();
    private final TextView[] zooms = new TextView[ZOOMS.length];
    private SurfaceView view;
    private TextView status, card;
    private FrameLayout cardBox;
    private View shutter, dark, cover; // cover hides the last picture while the camera is off
    private ImageButton flip, light, info, moon;
    private OrientationEventListener tilt;
    private boolean surfaceReady, cardOpen = true;
    private CamService attached;
    private int facing; // how far the buttons are turned now
    private float pinchZoom;
    static volatile boolean inFront;
    private View details, question; // the two contents of the box in the middle
    private TextView questionText;
    private Pairing.Request asking;
    private long touched; // or a viewer came: the screen goes dark a while after
    private int lastViewers;
    private String drawn = ""; // what the buttons show now, so they are only redrawn on a change

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);

        LinearLayout top = row();
        light = icon(R.drawable.light, "Light", v -> toggleLight());
        moon = icon(R.drawable.dark, "Dark screen", v -> setDark(true));
        info = icon(R.drawable.info, "Addresses", v -> { cardOpen = !cardOpen; refresh(); });
        spread(top, light, 48);
        spread(top, moon, 48);
        spread(top, info, 48);
        column.addView(top, new LinearLayout.LayoutParams(-1, dp(60)));

        FrameLayout stage = new FrameLayout(this) {
            /** Preview 9:16 as large as fits; the text box square, so it can turn without being cut off. */
            @Override protected void onMeasure(int ws, int hs) {
                int w = MeasureSpec.getSize(ws), h = MeasureSpec.getSize(hs);
                int pw = Math.min(w, h * 9 / 16);
                size(view, pw, pw * 16 / 9);
                int side = Math.min(Math.min(w, h) - dp(24), dp(360));
                size(cardBox, side, side);
                super.onMeasure(ws, hs);
            }
        };
        view = new SurfaceView(this);
        view.getHolder().setFixedSize(1280, 720);
        view.getHolder().addCallback(this);
        stage.addView(view, new FrameLayout.LayoutParams(1, 1, Gravity.CENTER));
        cardBox = new FrameLayout(this);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(16), dp(14), dp(16), dp(14));
        panel.setBackground(shape(0xcc101a1d, 8));
        status = text(17, Color.WHITE);
        card = text(14, 0xffcfd8dc);
        card.setPadding(0, dp(8), 0, 0);
        card.setTextIsSelectable(true);
        TextView code = text(14, 0xff4db6ac);
        code.setText("New code");
        code.setPadding(0, dp(14), 0, dp(4));
        code.setOnClickListener(v -> newCode());
        panel.addView(status);
        panel.addView(card);
        panel.addView(code);
        cardBox.addView(panel, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        details = panel;
        question = questionPanel();
        cardBox.addView(question, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        cover = new View(this);
        cover.setBackgroundColor(Color.BLACK);
        stage.addView(cover, new FrameLayout.LayoutParams(-1, -1));
        stage.addView(cardBox, new FrameLayout.LayoutParams(1, 1, Gravity.CENTER));
        turning.add(cardBox);
        column.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout lenses = row();
        for (int i = 0; i < ZOOMS.length; i++) {
            final float z = ZOOMS[i];
            TextView t = text(13, Color.WHITE);
            t.setGravity(Gravity.CENTER);
            t.setText(z < 1 ? ".5" : String.valueOf((int) z));
            t.setContentDescription("Zoom " + z);
            t.setOnClickListener(v -> change("zoom", z));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(40), dp(40));
            p.setMargins(dp(6), 0, dp(6), 0);
            lenses.addView(t, p);
            zooms[i] = t;
            turning.add(t);
        }
        column.addView(lenses, new LinearLayout.LayoutParams(-1, dp(56)));

        LinearLayout bottom = row();
        shutter = new View(this);
        shutter.setOnClickListener(v -> { if (CamService.running == null) begin(); else stopService(new Intent(this, CamService.class)); });
        flip = icon(R.drawable.flip, "Front or back camera", v -> change("switch", 1));
        spread(bottom, new View(this), 56);
        spread(bottom, shutter, 76);
        spread(bottom, flip, 56);
        column.addView(bottom, new LinearLayout.LayoutParams(-1, dp(104)));
        root.addView(column, new FrameLayout.LayoutParams(-1, -1));

        dark = new View(this);
        dark.setBackgroundColor(Color.BLACK);
        dark.setVisibility(View.GONE);
        dark.setContentDescription("Dark screen is on. Tap to go back.");
        dark.setOnClickListener(v -> setDark(false));
        root.addView(dark, new FrameLayout.LayoutParams(-1, -1));

        ScaleGestureDetector pinch = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector d) {
                CamService s = CamService.running;
                if (s == null) return false;
                pinchZoom = s.engine().zoom();
                return true;
            }
            @Override public boolean onScale(ScaleGestureDetector d) {
                pinchZoom = Math.max(0.5f, Math.min(10, pinchZoom * d.getScaleFactor()));
                change("zoom", pinchZoom);
                return true;
            }
        });
        stage.setOnTouchListener((v, e) -> {
            pinch.onTouchEvent(e);
            return true;
        });
        tilt = new OrientationEventListener(this) {
            @Override public void onOrientationChanged(int degrees) {
                int d = Net.quarter(degrees, facing);
                if (d != facing) { facing = d; turnButtons(d); }
            }
        };
        root.setOnApplyWindowInsetsListener((v, in) -> {
            Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            column.setPadding(i.left, i.top, i.right, i.bottom);
            return in;
        });
        setContentView(root);
    }

    private View questionPanel() {
        LinearLayout q = new LinearLayout(this);
        q.setOrientation(LinearLayout.VERTICAL);
        q.setPadding(dp(18), dp(18), dp(18), dp(18));
        q.setBackground(shape(0xf0101a1d, 8));
        questionText = text(18, Color.WHITE);
        q.addView(questionText);
        TextView yes = text(18, Color.WHITE), no = text(16, 0xffcfd8dc);
        yes.setText("Allow");
        yes.setBackground(shape(0xff00897b, 6));
        yes.setOnClickListener(v -> answer(true));
        no.setText("Don't allow");
        no.setOnClickListener(v -> answer(false));
        for (TextView t : new TextView[]{yes, no}) {
            t.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, dp(52));
            p.topMargin = dp(t == yes ? 18 : 6);
            q.addView(t, p);
        }
        q.setVisibility(View.GONE);
        return q;
    }

    private void answer(boolean yes) {
        CamService s = CamService.running;
        if (s != null) s.pairing().answer(asking, yes);
        if (yes) cardOpen = false; // connected: now the picture is what matters
        refresh();
    }

    private void showQuestion(CamService s) {
        Pairing.Request r = s == null ? null : s.pairing().waiting();
        if (r == asking) return;
        asking = r;
        question.setVisibility(r == null ? View.GONE : View.VISIBLE);
        details.setVisibility(r == null ? View.VISIBLE : View.GONE);
        if (r == null) return;
        questionText.setText("Allow " + r.name + " to use this camera?\n\nThe number on its screen must be " + r.number + ".");
        if (dark.getVisibility() == View.VISIBLE) setDark(false);
    }

    /** The phone was turned clockwise by d, so the buttons turn back by d, the short way round. */
    private void turnButtons(int d) {
        for (View v : turning) {
            float delta = ((-d - v.getRotation()) % 360 + 540) % 360 - 180;
            v.animate().rotation(v.getRotation() + delta).setDuration(250);
        }
    }

    /** For use while measuring: setLayoutParams would ask for another layout, for ever. */
    private static void size(View v, int width, int height) {
        v.getLayoutParams().width = width;
        v.getLayoutParams().height = height;
    }

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setGravity(Gravity.CENTER);
        return l;
    }

    /** Puts v in the middle of an equal share of the row. */
    private void spread(LinearLayout row, View v, int size) {
        FrameLayout f = new FrameLayout(this);
        f.addView(v, new FrameLayout.LayoutParams(dp(size), dp(size), Gravity.CENTER));
        row.addView(f, new LinearLayout.LayoutParams(0, -1, 1));
    }

    private ImageButton icon(int picture, String label, View.OnClickListener l) {
        ImageButton b = new ImageButton(this);
        b.setImageResource(picture);
        b.setContentDescription(label);
        b.setBackground(shape(0x33ffffff, 28));
        b.setOnClickListener(l);
        turning.add(b);
        return b;
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radius));
        return g;
    }

    private TextView text(int sp, int color) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private void change(String key, float value) {
        CamService s = CamService.running;
        if (s != null) s.engine().set(key, String.valueOf(value));
        ui.postDelayed(this::refresh, 100);
    }

    private void toggleLight() {
        CamService s = CamService.running;
        if (s != null) change("torch", s.engine().torch() ? 0 : 1);
    }

    private void newCode() {
        if (CamService.running != null) {
            android.widget.Toast.makeText(this, "Stop the camera first", android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        CamService.newCode(this);
        refresh();
    }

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
        touch();
        refresh();
    }

    @Override public void onUserInteraction() { touch(); }

    private void touch() {
        touched = android.os.SystemClock.elapsedRealtime();
        CamService s = CamService.running;
        if (s != null && dark.getVisibility() != View.VISIBLE) s.engine().wanted();
    }

    /** The screen and its preview make heat for nothing once the picture is set up. */
    private void darkWhenIdle(CamService s) {
        int n = s.viewers();
        if (n > lastViewers || s != attached) touched = android.os.SystemClock.elapsedRealtime();
        lastViewers = n;
        if (dark.getVisibility() != View.VISIBLE && asking == null
                && android.os.SystemClock.elapsedRealtime() - touched > (n > 0 ? 30000 : 60000)) setDark(true);
    }

    private void refresh() {
        CamService s = CamService.running;
        boolean on = s != null;
        if (!on && dark.getVisibility() == View.VISIBLE) { setDark(false); return; }
        if (s != attached) {
            attached = s;
            if (on) s.engine().setPreview(surfaceReady && dark.getVisibility() != View.VISIBLE ? view.getHolder().getSurface() : null);
        }
        if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        cover.setVisibility(on && !s.engine().resting() ? View.GONE : View.VISIBLE);

        String line = CamService.startError != null ? CamService.startError : "Camera is off";
        boolean trouble = !on, torch = false, hasTorch = false;
        float zoom = 1, zoomMin = 1, zoomMax = 1;
        if (on) {
            try {
                JSONObject o = new JSONObject(s.state());
                int n = o.getInt("viewers");
                trouble = !o.isNull("error");
                line = trouble ? o.getString("error")
                        : o.getBoolean("resting") ? "Resting until a computer connects\n" + o.getDouble("temperature") + " °C"
                        : (n == 0 ? "On, nobody watching" : n == 1 ? "On, 1 viewer" : "On, " + n + " viewers")
                        + "\n" + o.getInt("height") + "p, " + o.getInt("measuredFps") + " fps, " + o.getDouble("temperature") + " °C"
                        + (o.getInt("cooling") > 0 ? "\nWarm, so running lighter" : "");
                torch = o.getBoolean("torch");
                hasTorch = o.getBoolean("hasTorch");
                zoom = (float) o.getDouble("zoom");
                zoomMin = (float) o.getDouble("zoomMin");
                zoomMax = (float) o.getDouble("zoomMax");
            } catch (JSONException e) { line = "On"; }
        }
        String look = on + " " + torch + hasTorch + zoom + " " + zoomMin + " " + zoomMax;
        if (!look.equals(drawn)) {
            drawn = look;
            drawButtons(on, torch, hasTorch, zoom, zoomMin, zoomMax);
        }
        showQuestion(s);
        cardBox.setVisibility(cardOpen || trouble || asking != null ? View.VISIBLE : View.GONE);
        set(status, line);
        String c = CamService.code(this);
        List<String> ips = Net.addresses();
        set(card, ips.isEmpty() ? "No Wi-Fi. USB still works.\nCode: " + c
                : "Video (OBS, VLC)\nrtsp://" + ips.get(0) + ":" + CamService.VIDEO_PORT + "/" + c
                + "\n\nControls (browser)\nhttp://" + ips.get(0) + ":" + CamService.CONTROL_PORT + "/" + c + "/");
    }

    private void drawButtons(boolean on, boolean torch, boolean hasTorch, float zoom, float zoomMin, float zoomMax) {
        // like a record button: a red disc to start, a red square to stop
        GradientDrawable ring = shape(0, 38), core = shape(0xffe53935, on ? 6 : 32);
        ring.setStroke(dp(4), Color.WHITE);
        android.graphics.drawable.LayerDrawable button = new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[]{ring, core});
        button.setLayerInset(1, dp(on ? 23 : 8), dp(on ? 23 : 8), dp(on ? 23 : 8), dp(on ? 23 : 8));
        shutter.setBackground(button);
        shutter.setContentDescription(on ? "Stop" : "Start");

        flip.setAlpha(on ? 1 : .4f);
        moon.setAlpha(on ? 1 : .4f);
        light.setAlpha(on && hasTorch ? 1 : .4f);
        light.setBackground(shape(torch ? 0xff00897b : 0x33ffffff, 28));
        int now = 0;
        for (int i = 0; i < ZOOMS.length; i++) if (zoom >= ZOOMS[i] - .06f) now = i;
        for (int i = 0; i < ZOOMS.length; i++) {
            boolean can = on && ZOOMS[i] >= zoomMin - .06f && ZOOMS[i] <= zoomMax;
            zooms[i].setVisibility(can ? View.VISIBLE : View.INVISIBLE);
            zooms[i].setBackground(shape(i == now ? 0xff00897b : 0x66000000, 20));
            String label = i == now ? shorten(zoom) + "×" : shorten(ZOOMS[i]);
            set(zooms[i], label);
        }
    }

    private static String shorten(float z) {
        String s = String.valueOf(Math.round(z * 10) / 10f);
        if (s.endsWith(".0")) s = s.substring(0, s.length() - 2);
        return s.startsWith("0.") ? s.substring(1) : s;
    }

    private static void set(TextView t, String s) { if (!s.contentEquals(t.getText())) t.setText(s); }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            refresh();
            if (CamService.running != null) darkWhenIdle(CamService.running);
            ui.postDelayed(this, 500);
        }
    };

    @Override protected void onStart() { super.onStart(); inFront = true; touch(); getSystemService(android.app.NotificationManager.class).cancel(2); ui.post(tick); tilt.enable(); }

    @Override protected void onStop() { super.onStop(); inFront = false; ui.removeCallbacks(tick); tilt.disable(); }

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
