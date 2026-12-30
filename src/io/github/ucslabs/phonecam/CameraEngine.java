package io.github.ucslabs.phonecam;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureRequest.Builder;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.OrientationEventListener;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Camera to H.264. Everything runs on one thread; other threads only post work or read the volatile fields. */
@SuppressLint("MissingPermission")
final class CameraEngine {
    interface Sink {
        /** The picture has a new size: many players (OBS too) freeze on that, so they must connect again. */
        void sizeChanged();
        void parameterSets(byte[] sps, byte[] pps);
        void frame(byte[] annexB, long ptsUs, boolean key);
        /** Is anyone looking at the video now? */
        boolean watched();
    }

    static final String TAG = "PhoneCam";
    private static final Size[] SIZES = {new Size(1280, 720), new Size(1920, 1080), new Size(3840, 2160)};
    static final int AUTO = -1;
    private static final int[] RATES = {30, 60};
    /** Most pictures a second at Android's heat levels: none, light, moderate, severe, critical. The picture size never changes. */
    private static final int[] COOLER = {60, 30, 24, 15, 15};
    private static final long COOL_AGAIN_MS = 120000; // faster again only after this long at a lower level

    private final CameraManager manager;
    private final SharedPreferences prefs;
    private final Sink sink;
    private final HandlerThread thread = new HandlerThread("camera");
    private final Handler h;

    private CameraDevice device;
    private CameraCaptureSession session;
    private MediaCodec codec;
    private Surface encoderSurface, preview;
    private Turner turner; // null when the picture goes straight to the encoder
    private long ptsShift = Long.MIN_VALUE, lastPts;
    private CameraCharacteristics info;
    private boolean running;
    private int generation; // callbacks from an older start are ignored

    private volatile String camera, error;
    private volatile int height, fps, mbps, turn;
    private volatile boolean mirror, tall;
    private Size sentSize;
    private volatile int turnSetting; // 0, 90, 180, 270 or AUTO: turn is what it comes to now
    private int held = 270, tilt = -1; // quarter turns of the phone: used now, and seen last
    private final OrientationEventListener tilts;
    private volatile float zoom = 1, zoomMin = 1, zoomMax = 1;
    private volatile int ev, evMin, evMax;
    private volatile boolean aeLock, awbLock, afLock, torch, hasTorch, hasFocus;
    private volatile String options = "\"cameras\":[],\"heights\":[],\"rates\":[]";
    private volatile int measuredFps;
    private int frameCount;
    private long frameWindow;
    private volatile boolean resting; // nobody watched for a while: the camera is off until someone does
    private volatile int restAfter = 60; // seconds, 0 = never
    private long lastWanted;
    private int heat; // what Android says now
    private volatile int cooling, rate = 30; // the heat level acted on, and the pictures a second asked from the camera

    CameraEngine(Context c, SharedPreferences prefs, Sink sink) {
        manager = c.getSystemService(CameraManager.class);
        this.prefs = prefs;
        this.sink = sink;
        camera = prefs.getString("camera", "");
        height = prefs.getInt("height", 1080);
        fps = prefs.getInt("fps", 30);
        mbps = prefs.getInt("mbps", 12);
        turnSetting = prefs.getInt("turnSetting", AUTO);
        mirror = prefs.getBoolean("mirror", false);
        tall = prefs.getBoolean("tall", false);
        thread.start();
        h = new Handler(thread.getLooper());
        tilts = new OrientationEventListener(c) {
            @Override public void onOrientationChanged(int degrees) { h.post(() -> tilted(degrees)); }
        };
    }

    /** The video follows the phone once it has been held the new way for a moment, not at every wobble. */
    private void tilted(int degrees) {
        int d = Net.quarter(degrees, tilt < 0 ? held : tilt);
        if (d == tilt) return;
        boolean first = tilt < 0;
        tilt = d;
        h.removeCallbacks(follow);
        h.postDelayed(follow, first ? 0 : 500);
    }

    private final Runnable follow = this::followTilt;

    private void followTilt() {
        if (tilt < 0 || tilt == held) return;
        held = tilt;
        if (turnSetting == AUTO && running && info != null && wantedTurn() != turn) reopen();
    }

    private int wantedTurn() {
        if (turnSetting != AUTO) return turnSetting;
        Integer sensor = info.get(CameraCharacteristics.SENSOR_ORIENTATION), f = info.get(CameraCharacteristics.LENS_FACING);
        return Net.upright(sensor == null ? 90 : sensor, f != null && f == CameraCharacteristics.LENS_FACING_FRONT, held);
    }

    void start() {
        tilts.enable();
        // the first tilt reading usually arrives in this time, which saves a restart right after the start
        h.postDelayed(() -> { running = true; lastWanted = System.nanoTime(); open(); restWhenIdle(); }, 250);
    }

    /** Someone wants to see the picture: on the phone's screen, or a viewer that connects. */
    void wanted() {
        h.post(() -> {
            lastWanted = System.nanoTime();
            if (!resting) return;
            resting = false;
            if (running) open();
        });
    }

    boolean resting() { return resting; }

    private void restWhenIdle() {
        if (!running) return;
        if (sink.watched()) lastWanted = System.nanoTime();
        else if (!resting && restAfter > 0 && System.nanoTime() - lastWanted > restAfter * 1000000000L) {
            resting = true;
            error = null;
            close();
        }
        h.postDelayed(this::restWhenIdle, 1000);
    }

    /** Android's heat level changed. Slower at once, faster again only when it has stayed cooler for a while. */
    void heat(int level) {
        h.post(() -> {
            heat = Math.max(0, Math.min(COOLER.length - 1, level));
            h.removeCallbacks(cooler);
            if (heat > cooling) cooler.run();
            else if (heat < cooling) h.postDelayed(cooler, COOL_AGAIN_MS);
        });
    }

    private final Runnable cooler = this::followHeat;

    private void followHeat() {
        cooling = heat;
        repeat();
        applyBitrate();
    }

    /** The wanted rate, or the best this camera has below what the heat allows. */
    private int rateNow() {
        int most = COOLER[cooling], best = 0;
        if (fps <= most) return fps;
        Range<Integer>[] all = info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (all != null) for (Range<Integer> r : all) if (r.getUpper() <= most) best = Math.max(best, r.getUpper());
        return best >= 10 ? best : fps;
    }

    private int mbpsNow() { return cooling < 4 ? mbps : Math.max(1, mbps / 3); }

    void stop() {
        tilts.disable();
        h.post(() -> {
            running = false;
            close();
            thread.quitSafely();
        });
    }

    /** Null removes the preview. Waits for the camera to let go, because Android destroys the surface right after. */
    void setPreview(Surface s) {
        CountDownLatch done = new CountDownLatch(1);
        boolean posted = h.post(() -> {
            if (preview != s) {
                preview = s;
                if (device != null) newSession();
            }
            done.countDown();
        });
        if (posted && s == null) {
            try { done.await(700, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    float zoom() { return zoom; }

    boolean torch() { return torch; }

    void keyFrame() {
        h.post(() -> {
            if (codec == null) return;
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            try { codec.setParameters(b); } catch (IllegalStateException e) { Log.w(TAG, "key frame", e); }
        });
    }

    String set(String key, String value) {
        final float v;
        try {
            v = key.equals("camera") ? 0 : Float.parseFloat(value);
        } catch (NumberFormatException e) { return "not a number"; }
        if (Float.isNaN(v)) return "not a number";
        switch (key) {
            case "camera":
                if (!cameraExists(value)) return "no such camera";
                h.post(() -> choose(value));
                return null;
            case "switch":
                h.post(this::switchCamera);
                return null;
            case "turn":
                if (v != AUTO && v != 0 && v != 90 && v != 180 && v != 270) return "turn must be -1 (auto), 0, 90, 180 or 270";
                h.post(() -> { turnSetting = (int) v; save(); reopen(); });
                return null;
            case "tall":
                h.post(() -> { tall = v != 0; save(); reopen(); });
                return null;
            case "mirror":
                h.post(() -> { mirror = v != 0; save(); reopen(); });
                return null;
            case "height":
                h.post(() -> { height = (int) v; save(); reopen(); });
                return null;
            case "fps":
                h.post(() -> { fps = (int) v; save(); reopen(); });
                return null;
            case "mbps":
                h.post(() -> { mbps = Math.max(1, Math.min(60, (int) v)); save(); applyBitrate(); });
                return null;
            case "restAfter":
                h.post(() -> { restAfter = v <= 0 ? 0 : (int) Math.max(5, Math.min(86400, v)); lastWanted = System.nanoTime(); });
                return null;
            case "zoom": h.post(() -> { zoom = Math.max(zoomMin, Math.min(zoomMax, v)); repeat(); }); return null;
            case "ev": h.post(() -> { ev = Math.max(evMin, Math.min(evMax, Math.round(v))); repeat(); }); return null;
            case "aeLock": h.post(() -> { aeLock = v != 0; repeat(); }); return null;
            case "awbLock": h.post(() -> { awbLock = v != 0; repeat(); }); return null;
            case "torch": h.post(() -> { torch = v != 0 && hasTorch; repeat(); }); return null;
            case "afLock": h.post(() -> { afLock = v != 0 && hasFocus; focus(); }); return null;
            default: return "unknown setting";
        }
    }

    void state(JSONObject o) throws JSONException {
        JSONObject opt = new JSONObject("{" + options + "}");
        for (String k : new String[]{"cameras", "heights", "rates"}) o.put(k, opt.get(k));
        o.put("camera", camera).put("height", height).put("fps", fps).put("mbps", mbps)
                .put("turn", turn).put("turnSetting", turnSetting).put("mirror", mirror).put("tall", tall)
                .put("zoom", zoom).put("zoomMin", zoomMin).put("zoomMax", zoomMax)
                .put("ev", ev).put("evMin", evMin).put("evMax", evMax)
                .put("aeLock", aeLock).put("awbLock", awbLock).put("afLock", afLock).put("torch", torch)
                .put("hasTorch", hasTorch).put("hasFocus", hasFocus)
                .put("measuredFps", System.nanoTime() - frameWindow > 3000000000L ? 0 : measuredFps)
                .put("resting", resting).put("restAfter", restAfter).put("rate", rate)
                .put("cooling", rate < fps || cooling >= 4 ? cooling : 0)
                .put("error", error == null ? JSONObject.NULL : error);
    }

    private void save() {
        prefs.edit().putString("camera", camera).putInt("height", height).putInt("fps", fps).putInt("mbps", mbps)
                .putInt("turnSetting", turnSetting).putBoolean("mirror", mirror).putBoolean("tall", tall).apply();
    }

    private void resetLive() {
        zoom = 1;
        ev = 0;
        aeLock = awbLock = afLock = torch = false;
    }

    private boolean cameraExists(String id) {
        try {
            for (String c : manager.getCameraIdList()) if (c.equals(id)) return true;
        } catch (Exception e) { Log.w(TAG, "camera list", e); }
        return false;
    }

    private Integer facing(String id) {
        try {
            return manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
        } catch (Exception e) {
            Log.w(TAG, "facing", e);
            return null;
        }
    }

    private void choose(String id) {
        Integer from = facing(camera), to = facing(id);
        // front and back sensors sit opposite ways, so a phone held upright needs the other quarter turn
        if (from != null && to != null && !from.equals(to) && turnSetting > 0 && turnSetting % 180 != 0)
            turnSetting = 360 - turnSetting;
        camera = id;
        resetLive();
        save();
        reopen();
    }

    /** Front to back, or back to front. */
    private void switchCamera() {
        Integer now = facing(camera);
        int want = now != null && now == CameraCharacteristics.LENS_FACING_FRONT
                ? CameraCharacteristics.LENS_FACING_BACK : CameraCharacteristics.LENS_FACING_FRONT;
        try {
            for (String id : manager.getCameraIdList()) {
                Integer f = facing(id);
                if (f != null && f == want) { choose(id); return; }
            }
        } catch (Exception e) { Log.w(TAG, "switch", e); }
    }

    private void reopen() {
        close();
        if (running && !resting) open();
    }

    private void retry(String why, int gen) {
        if (gen != generation) return;
        Log.w(TAG, why);
        close();
        error = why;
        final int g = generation;
        h.postDelayed(() -> { if (running && g == generation) open(); }, 3000);
    }

    private void open() {
        final int gen = ++generation;
        try {
            readCamera();
            startEncoder(gen);
            manager.openCamera(camera, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) {
                    if (gen != generation) { d.close(); return; }
                    device = d;
                    newSession();
                }
                @Override public void onDisconnected(CameraDevice d) {
                    d.close();
                    retry("Another app is using the camera. Trying again.", gen);
                }
                @Override public void onError(CameraDevice d, int code) {
                    d.close();
                    retry("Camera error " + code + ". Trying again.", gen);
                }
            }, h);
        } catch (Exception e) {
            Log.w(TAG, "open", e);
            retry("Camera could not start: " + e.getMessage(), gen);
        }
    }

    /** Reads what this camera can do and corrects settings it cannot. */
    private void readCamera() throws Exception {
        String[] ids = manager.getCameraIdList();
        if (ids.length == 0) throw new IllegalStateException("this device has no camera");
        if (!cameraExists(camera)) {
            camera = ids[0];
            for (String id : ids) {
                Integer f = facing(id);
                if (f != null && f == CameraCharacteristics.LENS_FACING_BACK) { camera = id; break; }
            }
        }
        JSONArray cams = new JSONArray();
        int back = 0, front = 0, ext = 0;
        for (String id : ids) {
            Integer f = facing(id);
            String name = f != null && f == CameraCharacteristics.LENS_FACING_FRONT ? "Front" + (front++ > 0 ? " " + front : "")
                    : f != null && f == CameraCharacteristics.LENS_FACING_BACK ? "Back" + (back++ > 0 ? " " + back : "")
                    : "External" + (ext++ > 0 ? " " + ext : "");
            cams.put(new JSONObject().put("id", id).put("name", name));
        }
        info = manager.getCameraCharacteristics(camera);
        turn = wantedTurn();
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        List<Integer> heights = new ArrayList<>();
        for (Size s : map.getOutputSizes(MediaCodec.class))
            for (Size w : SIZES) if (w.equals(s)) heights.add(s.getHeight());
        if (heights.isEmpty()) throw new IllegalStateException("no 720p, 1080p or 4K video on this camera");
        heights.sort(null);
        if (!heights.contains(height)) height = heights.contains(1080) ? 1080 : heights.get(0);
        long min = map.getOutputMinFrameDuration(MediaCodec.class, size());
        List<Integer> rates = new ArrayList<>();
        for (int r : RATES) if (rateRange(r) != null && (min == 0 || min <= 1010000000L / r)) rates.add(r);
        if (rates.isEmpty()) rates.add(30);
        if (!rates.contains(fps)) fps = rates.get(0);
        options = "\"cameras\":" + cams + ",\"heights\":" + new JSONArray(heights) + ",\"rates\":" + new JSONArray(rates);

        Range<Float> z = info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        zoomMin = z == null ? 1 : z.getLower();
        zoomMax = z == null ? 1 : Math.min(z.getUpper(), 10);
        zoom = Math.max(zoomMin, Math.min(zoomMax, zoom));
        Range<Integer> e = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        evMin = e == null ? 0 : e.getLower();
        evMax = e == null ? 0 : e.getUpper();
        hasTorch = Boolean.TRUE.equals(info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
        hasFocus = has(info.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES), CaptureRequest.CONTROL_AF_MODE_AUTO);
    }

    private Size size() {
        for (Size s : SIZES) if (s.getHeight() == height) return s;
        return SIZES[1];
    }

    private Range<Integer> rateRange(int rate) {
        Range<Integer> best = null;
        Range<Integer>[] all = info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (all != null) for (Range<Integer> r : all)
            if (r.getUpper() == rate && (best == null || r.getLower() > best.getLower())) best = r;
        return best;
    }

    private static boolean has(int[] list, int want) {
        if (list != null) for (int i : list) if (i == want) return true;
        return false;
    }

    private void startEncoder(int gen) throws Exception {
        MediaFormat f = format();
        f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
        f.setInteger(MediaFormat.KEY_PRIORITY, 0);
        f.setInteger(MediaFormat.KEY_LATENCY, 1);
        f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        codec = MediaCodec.createEncoderByType("video/avc");
        try {
            configure(f, gen);
        } catch (Exception e) { // some encoders refuse the low-delay settings
            Log.w(TAG, "encoder: plain settings", e);
            codec.release();
            codec = MediaCodec.createEncoderByType("video/avc");
            configure(format(), gen);
        }
        encoderSurface = codec.createInputSurface();
        ptsShift = Long.MIN_VALUE;
        codec.start();
        Size out = outSize();
        if (sentSize != null && !sentSize.equals(out)) sink.sizeChanged();
        sentSize = out;
        if (turn != 0 || mirror || tall)
            turner = new Turner(encoderSurface, size().getWidth(), size().getHeight(), out.getWidth(), out.getHeight(), turn, mirror, h);
    }

    /** Stays the same however the phone is held. */
    private Size outSize() {
        Size s = size();
        return tall ? new Size(s.getHeight(), s.getWidth()) : s;
    }

    private MediaFormat format() {
        MediaFormat f = MediaFormat.createVideoFormat("video/avc", outSize().getWidth(), outSize().getHeight());
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, mbpsNow() * 1000000);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        return f;
    }

    private void configure(MediaFormat f, int gen) {
        codec.setCallback(new MediaCodec.Callback() {
            @Override public void onInputBufferAvailable(MediaCodec c, int i) { }
            @Override public void onOutputBufferAvailable(MediaCodec c, int i, MediaCodec.BufferInfo b) {
                if (gen != generation) return;
                byte[] d = new byte[b.size];
                try {
                    ByteBuffer buf = c.getOutputBuffer(i);
                    buf.position(b.offset);
                    buf.get(d);
                    c.releaseOutputBuffer(i, false);
                } catch (IllegalStateException e) { return; }
                if ((b.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) { params(d); return; }
                if (d.length == 0) return;
                count();
                // cameras use different clocks: line each start up with ours, so time never jumps for a viewer
                if (ptsShift == Long.MIN_VALUE)
                    ptsShift = Math.max(System.nanoTime() / 1000, lastPts + 1000000 / fps) - b.presentationTimeUs;
                lastPts = b.presentationTimeUs + ptsShift;
                sink.frame(d, lastPts, (b.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0);
            }
            @Override public void onError(MediaCodec c, MediaCodec.CodecException e) {
                retry("Video encoder error. Trying again.", gen);
            }
            @Override public void onOutputFormatChanged(MediaCodec c, MediaFormat m) {
                ByteBuffer a = m.getByteBuffer("csd-0"), b = m.getByteBuffer("csd-1");
                if (gen != generation || a == null) return;
                byte[] d = new byte[a.remaining() + (b == null ? 0 : b.remaining())];
                int n = a.remaining();
                a.duplicate().get(d, 0, n);
                if (b != null) b.duplicate().get(d, n, d.length - n);
                params(d);
            }
        }, h);
        codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
    }

    private void params(byte[] d) {
        byte[] sps = null, pps = null;
        for (byte[] n : H264.split(d)) {
            if (H264.type(n) == H264.SPS) sps = n;
            if (H264.type(n) == H264.PPS) pps = n;
        }
        if (sps != null && pps != null) sink.parameterSets(sps, pps);
    }

    private void count() {
        long now = System.nanoTime();
        frameCount++;
        if (now - frameWindow >= 1000000000L) {
            measuredFps = Math.round(frameCount * 1e9f / (now - frameWindow));
            frameWindow = now;
            frameCount = 0;
        }
    }

    private void applyBitrate() {
        if (codec == null) return;
        Bundle b = new Bundle();
        b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, mbpsNow() * 1000000);
        try { codec.setParameters(b); } catch (IllegalStateException e) { Log.w(TAG, "bitrate", e); }
    }

    private void newSession() {
        final int gen = generation;
        List<OutputConfiguration> out = new ArrayList<>();
        out.add(new OutputConfiguration(videoTarget()));
        final Surface shown = preview != null && preview.isValid() ? preview : null;
        if (shown != null) out.add(new OutputConfiguration(shown));
        session = null; // creating a new one closes the old one
        try {
            device.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR, out, h::post,
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession s) {
                            if (gen != generation || shown != (preview != null && preview.isValid() ? preview : null)) return;
                            session = s;
                            error = null;
                            if (afLock) focus(); else repeat();
                        }
                        @Override public void onConfigureFailed(CameraCaptureSession s) {
                            retry("The camera refused these settings. Try a lower resolution or frame rate.", gen);
                        }
                    }));
        } catch (Exception e) {
            Log.w(TAG, "session", e);
            retry("Camera could not start: " + e.getMessage(), gen);
        }
    }

    private Surface videoTarget() { return turner != null ? turner.input() : encoderSurface; }

    private Builder request() throws Exception {
        Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
        b.addTarget(videoTarget());
        if (preview != null && preview.isValid()) b.addTarget(preview);
        Range<Integer> r = rateRange(rate = rateNow());
        if (r != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, r);
        if (zoomMax > zoomMin) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev);
        b.set(CaptureRequest.CONTROL_AE_LOCK, aeLock);
        b.set(CaptureRequest.CONTROL_AWB_LOCK, awbLock);
        if (hasTorch) b.set(CaptureRequest.FLASH_MODE, torch ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
        int[] af = info.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        if (afLock) b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
        else if (has(af, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO))
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        return b;
    }

    private void repeat() {
        if (session == null) return;
        try {
            session.setRepeatingRequest(request().build(), null, h);
        } catch (Exception e) { // the camera is closing; its own callback restarts it
            Log.w(TAG, "request", e);
        }
    }

    /** Lock: focus once on what is in front now and stay there. Unlock: back to continuous focus. */
    private void focus() {
        repeat();
        if (session == null) return;
        try {
            Builder b = request();
            b.set(CaptureRequest.CONTROL_AF_TRIGGER,
                    afLock ? CaptureRequest.CONTROL_AF_TRIGGER_START : CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
            session.capture(b.build(), null, h);
        } catch (Exception e) { Log.w(TAG, "focus", e); }
    }

    private void close() {
        generation++;
        session = null;
        if (device != null) { device.close(); device = null; }
        if (turner != null) { turner.release(); turner = null; }
        if (codec != null) {
            try { codec.stop(); } catch (IllegalStateException e) { Log.w(TAG, "encoder stop", e); }
            codec.release();
            codec = null;
        }
        if (encoderSurface != null) { encoderSurface.release(); encoderSurface = null; }
    }
}
