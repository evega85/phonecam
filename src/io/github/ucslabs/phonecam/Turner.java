package io.github.ucslabs.phonecam;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Turns and mirrors the camera picture on its way to the encoder. Only used when needed: without it the camera
 * writes straight to the encoder, which is cooler. Create, use and release on the handler's thread.
 */
final class Turner {
    private static final String VERTEX = "attribute vec2 p; attribute vec2 t; varying vec2 v;"
            + "void main(){gl_Position=vec4(p,0.,1.);v=t;}";
    private static final String FRAGMENT = "#extension GL_OES_EGL_image_external : require\n"
            + "precision mediump float; varying highp vec2 v; uniform samplerExternalOES s;"
            + "void main(){gl_FragColor=texture2D(s,v);}";

    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface target = EGL14.EGL_NO_SURFACE;
    private SurfaceTexture texture;
    private Surface input;

    /** width x height is the camera picture, outWidth x outHeight the encoder's: the turned picture is fitted into it, with black bars. */
    Turner(Surface encoder, int width, int height, int outWidth, int outHeight, int degrees, boolean mirror, Handler h) {
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] version = new int[2];
            check(EGL14.eglInitialize(display, version, 0, version, 1), "initialize");
            EGLConfig[] config = new EGLConfig[1];
            int[] count = new int[1];
            check(EGL14.eglChooseConfig(display, new int[]{EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE},
                    0, config, 0, 1, count, 0) && count[0] > 0, "config");
            context = EGL14.eglCreateContext(display, config[0], EGL14.EGL_NO_CONTEXT,
                    new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
            check(context != EGL14.EGL_NO_CONTEXT, "context");
            target = EGL14.eglCreateWindowSurface(display, config[0], encoder, new int[]{EGL14.EGL_NONE}, 0);
            check(target != EGL14.EGL_NO_SURFACE, "surface");
            check(EGL14.eglMakeCurrent(display, target, target, context), "current");

            int program = GLES20.glCreateProgram();
            GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, VERTEX));
            GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT));
            GLES20.glLinkProgram(program);
            GLES20.glUseProgram(program);
            attribute(program, "p", new float[]{-1, 1, 1, 1, -1, -1, 1, -1}); // top left, top right, bottom left, bottom right
            attribute(program, "t", corners(degrees, mirror));
            int[] id = new int[1];
            GLES20.glGenTextures(1, id, 0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id[0]);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            boolean side = degrees % 180 != 0;
            int w = side ? height : width, h2 = side ? width : height;
            float fit = Math.min((float) outWidth / w, (float) outHeight / h2);
            w = Math.round(w * fit);
            h2 = Math.round(h2 * fit);
            GLES20.glViewport((outWidth - w) / 2, (outHeight - h2) / 2, w, h2);
            GLES20.glClearColor(0, 0, 0, 1);
            int error = GLES20.glGetError();
            check(error == GLES20.GL_NO_ERROR, "GL " + error);

            texture = new SurfaceTexture(id[0]);
            texture.setDefaultBufferSize(width, height);
            texture.setOnFrameAvailableListener(t -> draw(), h);
            input = new Surface(texture);
        } catch (RuntimeException e) {
            release();
            throw e;
        }
    }

    /** The camera writes here. */
    Surface input() { return input; }

    /**
     * Where each output corner comes from in the camera picture (0,0 is its top left). The texture's own matrix is left
     * out on purpose: it turns the picture for a phone held upright, and "0 degrees" must equal the direct path.
     */
    static float[] corners(int degrees, boolean mirror) {
        float[] out = new float[8];
        for (int i = 0; i < 4; i++) {
            float x = i % 2, y = i / 2;
            if (mirror) x = 1 - x;
            float u, v;
            switch (degrees) {
                case 90: u = y; v = 1 - x; break;
                case 180: u = 1 - x; v = 1 - y; break;
                case 270: u = 1 - y; v = x; break;
                default: u = x; v = y;
            }
            out[2 * i] = u;
            out[2 * i + 1] = v;
        }
        return out;
    }

    private void draw() {
        if (texture == null) return; // a late frame after release
        texture.updateTexImage();
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        EGLExt.eglPresentationTimeANDROID(display, target, texture.getTimestamp());
        EGL14.eglSwapBuffers(display, target);
    }

    void release() {
        if (input != null) input.release();
        if (texture != null) texture.release();
        input = null;
        texture = null;
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (target != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, target);
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
            EGL14.eglReleaseThread();
        }
        display = EGL14.EGL_NO_DISPLAY;
    }

    private static int shader(int type, String source) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, source);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        check(ok[0] != 0, "shader " + GLES20.glGetShaderInfoLog(s));
        return s;
    }

    private static void attribute(int program, String name, float[] values) {
        FloatBuffer b = ByteBuffer.allocateDirect(values.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        b.put(values).position(0);
        int a = GLES20.glGetAttribLocation(program, name);
        GLES20.glEnableVertexAttribArray(a);
        int[] id = new int[1]; // a GL buffer: with a plain Java one, GL would read memory that Java may already have freed
        GLES20.glGenBuffers(1, id, 0);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, id[0]);
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, values.length * 4, b, GLES20.GL_STATIC_DRAW);
        GLES20.glVertexAttribPointer(a, 2, GLES20.GL_FLOAT, false, 0, 0);
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new IllegalStateException("turning the picture failed: " + what);
    }
}
