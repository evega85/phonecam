package io.github.ucslabs.phonecam;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import org.json.JSONException;
import org.json.JSONObject;

/** Keeps the camera and the servers running, also with the screen off. */
public final class CamService extends Service implements CameraEngine.Sink, ControlServer.Handler {
    static final int VIDEO_PORT = 8554, CONTROL_PORT = 8555, FIND_PORT = 8556;
    private static final String STOP = "stop";

    /** The running service, or null. Same process, so the screen can use it directly. */
    static volatile CamService running;
    static volatile String startError;

    private CameraEngine engine;
    private RtspServer video;
    private ControlServer control;
    private Pairing pairing;
    private PowerManager.WakeLock cpu;
    private WifiManager.WifiLock wifi;
    private WifiManager.MulticastLock hear; // lets questions to the whole network through
    private Finder finder;
    private PowerManager.OnThermalStatusChangedListener heat;

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("phonecam", MODE_PRIVATE); }

    static String code(Context c) {
        String s = prefs(c).getString("code", null);
        return s != null ? s : newCode(c);
    }

    /** Tells phones apart for the computer, also after a new address. Not secret. */
    private JSONObject identity() throws JSONException {
        String id = prefs(this).getString("id", null);
        if (id == null) prefs(this).edit().putString("id", id = Net.newCode()).apply();
        String name = Settings.Global.getString(getContentResolver(), Settings.Global.DEVICE_NAME);
        return new JSONObject().put("phonecam", 1).put("id", id).put("name", name == null || name.isEmpty() ? Build.MODEL : name)
                .put("video", VIDEO_PORT).put("control", CONTROL_PORT);
    }

    static String newCode(Context c) {
        String s = Net.newCode();
        prefs(c).edit().putString("code", s).apply();
        return s;
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent == null || STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (engine != null) return START_NOT_STICKY;
        startError = null;
        try {
            startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
            String code = code(this);
            engine = new CameraEngine(this, prefs(this), this);
            video = new RtspServer(code, new RtspServer.Listener() {
                @Override public void needKeyFrame() { engine.keyFrame(); }
                @Override public void wanted() { engine.wanted(); }
            });
            pairing = new Pairing(code, this::asked);
            control = new ControlServer(code, this, pairing);
            video.start(VIDEO_PORT);
            control.start(CONTROL_PORT);
            finder = new Finder(identity().toString().getBytes("UTF-8"));
            finder.start(FIND_PORT);
        } catch (IOException | JSONException | RuntimeException e) {
            Log.w(CameraEngine.TAG, "start", e);
            startError = "Could not start: " + e.getMessage();
            stopSelf();
            return START_NOT_STICKY;
        }
        PowerManager power = getSystemService(PowerManager.class);
        cpu = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phonecam:stream");
        cpu.acquire();
        wifi = getSystemService(WifiManager.class).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "phonecam");
        wifi.acquire();
        hear = getSystemService(WifiManager.class).createMulticastLock("phonecam");
        hear.acquire();
        engine.start();
        power.addThermalStatusListener(getMainExecutor(), heat = engine::heat);
        running = this;
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        running = null;
        if (heat != null) getSystemService(PowerManager.class).removeThermalStatusListener(heat);
        if (video != null) video.stop();
        if (control != null) control.stop();
        if (engine != null) engine.stop();
        if (finder != null) finder.stop();
        if (hear != null) hear.release();
        if (cpu != null) cpu.release();
        if (wifi != null) wifi.release();
        super.onDestroy();
    }

    CameraEngine engine() { return engine; }

    int viewers() { return video.viewers(); }

    @Override public boolean watched() { return video.viewers() > 0; }

    Pairing pairing() { return pairing; }

    /** The screen shows the question itself; this is for when the app is not in front. */
    private void asked(Pairing.Request r) {
        if (MainActivity.inFront) return;
        NotificationManager m = getSystemService(NotificationManager.class);
        m.createNotificationChannel(new NotificationChannel("ask", "A computer wants to connect", NotificationManager.IMPORTANCE_HIGH));
        PendingIntent open = PendingIntent.getActivity(this, 2, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        m.notify(2, new Notification.Builder(this, "ask").setSmallIcon(android.R.drawable.presence_video_online)
                .setContentTitle(r.name + " wants to use this camera").setContentText("Tap to allow or refuse. Number " + r.number)
                .setContentIntent(open).setAutoCancel(true).setTimeoutAfter(60000).build());
    }

    private Notification notification() {
        NotificationManager m = getSystemService(NotificationManager.class);
        m.createNotificationChannel(new NotificationChannel("on", "Camera is on", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, CamService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, "on").setSmallIcon(android.R.drawable.presence_video_online)
                .setContentTitle("PhoneCam is on").setContentText("The camera can be seen by devices that have your code.")
                .setContentIntent(open).setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build()).build();
    }

    @Override public void sizeChanged() { video.disconnectAll(); }

    @Override public void parameterSets(byte[] sps, byte[] pps) { video.setParameterSets(sps, pps); }

    @Override public void frame(byte[] d, long ptsUs, boolean key) { video.push(d, ptsUs, key); }

    @Override public byte[] page() {
        try (InputStream in = getAssets().open("control.html")) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = in.read(b)) > 0; ) o.write(b, 0, n);
            return o.toByteArray();
        } catch (IOException e) { return "The control page is missing from this build.".getBytes(); }
    }

    @Override public String state() {
        JSONObject o = new JSONObject();
        try {
            JSONObject me = identity();
            o.put("id", me.get("id")).put("name", me.get("name")).put("viewers", video.viewers());
            Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (b != null) o.put("battery", b.getIntExtra(BatteryManager.EXTRA_LEVEL, 0))
                    .put("temperature", b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0);
            engine.state(o);
        } catch (JSONException e) { Log.w(CameraEngine.TAG, "state", e); }
        return o.toString();
    }

    @Override public String set(String key, String value) { return engine.set(key, value); }
}
