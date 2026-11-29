package com.appslayer.official;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

// GPU identity from OpenGL itself: the GL_RENDERER / GL_VENDOR
// strings, read once through a tiny offscreen EGL context. This is
// the source CPU-Z uses (it opens a throwaway GL surface for the
// same strings); the renderer name — "Mali-G68 MC4", "Adreno (TM)
// 740" — is exact on every device and needs no permission and no
// sysfs access, which makes it the reliable non-root GPU model on
// MediaTek phones where the devfreq nodes are SELinux-locked.
// Blocking: call from a worker thread, never the UI thread. The
// result is cached for the process lifetime.
public class GpuGlReader {

    private static volatile boolean attempted = false;
    private static volatile String renderer = null;
    private static volatile String vendor = null;

    // {vendor, renderer}, either entry null when the GL stack did
    // not answer. Only the first call does the work.
    public static synchronized String[] fetch() {
        if (attempted) {
            return new String[]{vendor, renderer};
        }
        attempted = true;
        final String[] out = new String[2];
        final CountDownLatch done = new CountDownLatch(1);
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String[] values = readFromGl();
                    out[0] = values[0];
                    out[1] = values[1];
                } catch (Throwable ignored) {
                } finally {
                    done.countDown();
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
        try {
            done.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        vendor = PureCalc.cleanGpuRenderer(out[0]);
        renderer = PureCalc.cleanGpuRenderer(out[1]);
        return new String[]{vendor, renderer};
    }

    private static String[] readFromGl() {
        EGLDisplay display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (display == EGL14.EGL_NO_DISPLAY) {
            return new String[2];
        }
        EGLContext context = EGL14.EGL_NO_CONTEXT;
        EGLSurface surface = EGL14.EGL_NO_SURFACE;
        try {
            int[] version = new int[2];
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
                return new String[2];
            }
            int[] configAttribs = {
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_NONE,
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] numConfigs = new int[1];
            if (!EGL14.eglChooseConfig(display, configAttribs, 0,
                    configs, 0, 1, numConfigs, 0) || numConfigs[0] < 1) {
                return new String[2];
            }
            int[] contextAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
            context = EGL14.eglCreateContext(display, configs[0],
                    EGL14.EGL_NO_CONTEXT, contextAttribs, 0);
            if (context == EGL14.EGL_NO_CONTEXT) {
                return new String[2];
            }
            int[] surfaceAttribs = {EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE};
            surface = EGL14.eglCreatePbufferSurface(display, configs[0], surfaceAttribs, 0);
            if (surface == EGL14.EGL_NO_SURFACE) {
                return new String[2];
            }
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
                return new String[2];
            }
            return new String[]{
                    GLES20.glGetString(GLES20.GL_VENDOR),
                    GLES20.glGetString(GLES20.GL_RENDERER),
            };
        } finally {
            try {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (surface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(display, surface);
                }
                if (context != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(display, context);
                }
                EGL14.eglTerminate(display);
            } catch (Throwable ignored) {
            }
        }
    }
}
