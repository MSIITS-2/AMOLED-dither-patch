package app.dither;

import android.graphics.SurfaceTexture;
import android.media.*;
import android.opengl.*;
import android.os.*;
import android.util.Log;
import android.view.Surface;
import java.nio.*;
import java.util.*;
import java.util.concurrent.*;

public final class Dither {
    // ---- Settings (edit, then rebuild) ----
    static final int LEVELS = 4;            // shades per channel, 2 = strongest dither
    static final boolean MONO = false;      // black and white
    static final float BLACK_CUTOFF = 0.06f; // darker than this = pixel off
    static final int DOT_SIZE = 1;          // pattern size in screen pixels
    static final boolean PIXEL_OFF = false; // checkerboard: half the pixels off

    private static final Map<MediaCodec, Pipe> PIPES = new WeakHashMap<>();

    public static synchronized void configure(MediaCodec codec, MediaFormat format,
            Surface surface, MediaCrypto crypto, int flags) {
        close(codec);
        String mime = format.getString(MediaFormat.KEY_MIME);
        // Protected (DRM) video and non-video codecs are left untouched.
        boolean eligible = surface != null && crypto == null && flags == 0
                && mime != null && mime.startsWith("video/");
        Pipe pipe = eligible ? open(surface) : null;
        codec.configure(format, pipe == null ? surface : pipe.input, crypto, flags);
        if (pipe != null) PIPES.put(codec, pipe);
    }

    public static synchronized void setOutputSurface(MediaCodec codec, Surface surface) {
        Pipe old = PIPES.get(codec);
        if (old == null) { codec.setOutputSurface(surface); return; }
        if (old.output == surface) return;
        Pipe next = open(surface);
        codec.setOutputSurface(next == null ? surface : next.input);
        old.close();
        if (next == null) PIPES.remove(codec); else PIPES.put(codec, next);
    }

    public static synchronized void release(MediaCodec codec) {
        codec.release();
        close(codec);
    }

    private static void close(MediaCodec codec) {
        Pipe p = PIPES.remove(codec);
        if (p != null) p.close();
    }

    private static Pipe open(Surface output) {
        // A surface accepts only one producer, so drop any older pipe on it.
        for (Iterator<Pipe> i = PIPES.values().iterator(); i.hasNext(); ) {
            Pipe p = i.next();
            if (p.output == output) p.close();
        }
        Pipe p = new Pipe(output);
        if (p.run(p::init)) return p;
        p.close();
        return null;
    }

    private static final class Pipe {
        final Surface output;
        Surface input;
        private final HandlerThread thread = new HandlerThread("dither");
        private final Handler handler;
        private EGLDisplay display;
        private EGLContext context;
        private EGLSurface window;
        private SurfaceTexture texture;
        private int program, matrixLoc;
        private final float[] matrix = new float[16];
        private boolean closed;
        private FloatBuffer quad;

        Pipe(Surface output) {
            this.output = output;
            thread.start();
            handler = new Handler(thread.getLooper());
        }

        boolean run(Runnable task) {
            FutureTask<Void> f = new FutureTask<>(task, null);
            handler.post(f);
            try { f.get(2, TimeUnit.SECONDS); return true; }
            catch (Exception e) { Log.e("Dither", "GL failed", e); return false; }
        }

        void init() {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] v = new int[2];
            EGL14.eglInitialize(display, v, 0, v, 1);
            int[] attrs = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE};
            EGLConfig[] config = new EGLConfig[1];
            EGL14.eglChooseConfig(display, attrs, 0, config, 0, 1, v, 0);
            context = EGL14.eglCreateContext(display, config[0], EGL14.EGL_NO_CONTEXT,
                    new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
            window = EGL14.eglCreateWindowSurface(display, config[0], output,
                    new int[]{EGL14.EGL_NONE}, 0);
            if (!EGL14.eglMakeCurrent(display, window, window, context))
                throw new IllegalStateException("EGL " + EGL14.eglGetError());

            program = GLES20.glCreateProgram();
            attach(GLES20.GL_VERTEX_SHADER,
                "attribute vec2 p; uniform mat4 m; varying vec2 uv;"
              + "void main(){ gl_Position=vec4(p,0.,1.); uv=(m*vec4(p*.5+.5,0.,1.)).xy; }");
            attach(GLES20.GL_FRAGMENT_SHADER,
                "#extension GL_OES_EGL_image_external : require\n"
              + "precision highp float; uniform samplerExternalOES t; varying vec2 uv;"
              + "float b2(vec2 a){a=floor(a); return fract(a.x/2.+a.y*a.y*.75);}"
              + "float b8(vec2 a){return b2(.25*a)*.0625+b2(.5*a)*.25+b2(a);}"
              + "void main(){ vec3 c=texture2D(t,uv).rgb;"
              + (MONO ? "c=vec3(dot(c,vec3(.299,.587,.114)));" : "")
              + "c=max(c-" + BLACK_CUTOFF + ",0.)/(1.-" + BLACK_CUTOFF + ");"
              + "vec2 px=floor(gl_FragCoord.xy/" + (float) DOT_SIZE + ");"
              + "float n=" + (float) (LEVELS - 1) + ";"
              + "c=floor(c*n+b8(px)+.0078)/n;"
              + (PIXEL_OFF ? "c*=mod(floor(gl_FragCoord.x)+floor(gl_FragCoord.y),2.);" : "")
              + "gl_FragColor=vec4(c,1.); }");
            GLES20.glLinkProgram(program);
            int[] ok = new int[1];
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0);
            if (ok[0] == 0) throw new IllegalStateException(GLES20.glGetProgramInfoLog(program));
            GLES20.glUseProgram(program);
            matrixLoc = GLES20.glGetUniformLocation(program, "m");

            quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer();
            quad.put(new float[]{-1, -1, 1, -1, -1, 1, 1, 1}).position(0);
            int pos = GLES20.glGetAttribLocation(program, "p");
            GLES20.glEnableVertexAttribArray(pos);
            GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quad);

            int[] id = new int[1];
            GLES20.glGenTextures(1, id, 0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id[0]);
            texture = new SurfaceTexture(id[0]);
            texture.setOnFrameAvailableListener(t -> draw(), handler);
            input = new Surface(texture);
        }

        private void attach(int type, String source) {
            int s = GLES20.glCreateShader(type);
            GLES20.glShaderSource(s, source);
            GLES20.glCompileShader(s);
            GLES20.glAttachShader(program, s);
        }

        private void draw() {
            if (closed || !output.isValid()) return;
            try {
                texture.updateTexImage();
                texture.getTransformMatrix(matrix);
                int[] w = new int[1], h = new int[1];
                EGL14.eglQuerySurface(display, window, EGL14.EGL_WIDTH, w, 0);
                EGL14.eglQuerySurface(display, window, EGL14.EGL_HEIGHT, h, 0);
                GLES20.glViewport(0, 0, w[0], h[0]);
                GLES20.glUniformMatrix4fv(matrixLoc, 1, false, matrix, 0);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
                EGLExt.eglPresentationTimeANDROID(display, window, texture.getTimestamp());
                EGL14.eglSwapBuffers(display, window);
            } catch (RuntimeException e) {
                Log.e("Dither", "draw failed", e);
            }
        }

        void close() {
            if (closed || !thread.isAlive()) return;
            run(() -> {
                closed = true;
                if (input != null) input.release();
                if (texture != null) texture.release();
                if (display == null) return;
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (window != null) EGL14.eglDestroySurface(display, window);
                if (context != null) EGL14.eglDestroyContext(display, context);
            });
            thread.quitSafely();
        }
    }
}
