package app.vitranslator.phone.ps

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import app.vitranslator.phone.read.Frame
import app.vitranslator.phone.read.Levels
import app.vitranslator.phone.read.Snapshot
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The decoder's picture through the GPU: the decoder draws into a texture (`surface`), and a frame
 * is read by drawing that texture into a plain RGBA picture of `width` x `height` and copying it.
 *
 * The decoder's own buffers can't be read on every phone: Qualcomm's decoders (Snapdragon 8 Elite,
 * Android 16) ignore a request for CPU-readable buffers and write their compressed format, and
 * reading such a buffer's planes aborts the app (a null pointer inside Android). The GPU reads any
 * format the decoder writes.
 *
 * Every frame is taken from the decoder at once (it never waits); `onFrame` gets each one on the GL
 * thread, and its pixels are copied only if it's asked for them then (`Frame.snapshot`).
 */
class GlFrames(
    private val width: Int,
    private val height: Int,
    private val threaded: Boolean = false,
    /** The stream's black and white, stretched to the HDMI picture's on the reading thread ([Levels]). */
    private val levels: Levels = Levels.none(),
    private val onFrame: (Frame) -> Unit,
) {
    // (the picture's conversion, for every frame: at the display's priority, also with the screen off)
    private val thread = HandlerThread("ps-gl", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var eglConfig: EGLConfig? = null
    /** the screen's picture ([VideoOut]): every frame drawn into it too, while there is one */
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var windowFor: Surface? = null
    /** eglSwapInterval(0) was set for the current window (no waiting for the screen's refresh: lower delay, no judder) */
    private var swapSet = false
    /** the config can make window surfaces as well as the off-screen one */
    private var canShow = false
    private var texture = 0
    private var program = 0
    private var texture2: SurfaceTexture? = null
    private val matrix = FloatArray(16)
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).position(0) }
    private val pixels: ByteBuffer = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())

    // the threaded stream option (OpenGL ES 3): the copy goes into a pixel buffer the GPU fills on its own, and is
    // taken once a fence says it's done, so this thread never waits for the GPU (glReadPixels into memory does)
    private var es3 = false
    private var pbo = 0
    private var fence = 0L
    private var pending: ((Snapshot?) -> Unit)? = null

    /** Where the decoder draws (null when the GPU couldn't be set up). */
    var surface: Surface? = null
        private set

    /** Set up on the GL thread; false when the GPU can't be used (the reason is logged). */
    fun start(): Boolean {
        val done = CountDownLatch(1)
        var ok = false
        handler.post {
            ok = try {
                setUp()
                true
            } catch (e: RuntimeException) {
                Log.w(TAG, "GPU setup failed", e)
                false
            }
            done.countDown()
        }
        done.await(5, TimeUnit.SECONDS)
        return ok
    }

    private fun setUp() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize" }
        fun config(renderable: Int, types: Int): EGLConfig? {
            val attribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, renderable, EGL14.EGL_SURFACE_TYPE, types,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val n = IntArray(1)
            return if (EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, n, 0) && n[0] > 0) configs[0] else null
        }
        // (off-screen for the copies, and a window for the screen's picture when the GPU offers both)
        fun config(renderable: Int): EGLConfig? =
            config(renderable, EGL14.EGL_PBUFFER_BIT or EGL14.EGL_WINDOW_BIT)?.also { canShow = true }
                ?: config(renderable, EGL14.EGL_PBUFFER_BIT).also { canShow = false }
        var config: EGLConfig? = null
        if (threaded) {
            // (OpenGL ES 3 for the pixel buffer; a phone without it copies as without the option)
            config = config(EGL_OPENGL_ES3_BIT)
            if (config != null) {
                context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
                es3 = context != EGL14.EGL_NO_CONTEXT
            }
            if (!es3) Log.w(TAG, "no OpenGL ES 3: the frames are copied as without the threaded option")
        }
        if (!es3) {
            config = checkNotNull(config(EGL14.EGL_OPENGL_ES2_BIT)) { "no RGBA config" }
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        }
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        eglConfig = config
        // (the picture is drawn into this off-screen surface, the size of the stream)
        eglSurface = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, width, EGL14.EGL_HEIGHT, height, EGL14.EGL_NONE), 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreatePbufferSurface" }
        check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) { "eglMakeCurrent" }

        program = program(VERTEX, FRAGMENT)
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        texture = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        if (es3) {
            val b = IntArray(1)
            GLES30.glGenBuffers(1, b, 0)
            pbo = b[0]
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo)
            GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, width * height * 4, null, GLES30.GL_STREAM_READ)
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        }

        val st = SurfaceTexture(texture)
        st.setDefaultBufferSize(width, height)
        st.setOnFrameAvailableListener({ frame() }, handler)
        texture2 = st
        surface = Surface(st)
        // (the screen's picture going away: let go of it here, on this thread, before it's gone)
        VideoOut.release = release@{ s ->
            if (Thread.currentThread() === thread) {
                if (s === windowFor) dropWindow()
                return@release
            }
            val done = CountDownLatch(1)
            handler.post {
                if (s === windowFor) dropWindow()
                done.countDown()
            }
            done.await(500, TimeUnit.MILLISECONDS)
        }
    }

    /** The frame just taken drawn on the screen's picture too ([VideoOut]), when there is one. */
    private fun show() {
        if (!canShow) return
        val s = VideoOut.surface
        if (s !== windowFor) {
            dropWindow()
            if (s != null && s.isValid) {
                window = try {
                    EGL14.eglCreateWindowSurface(display, eglConfig, s, intArrayOf(EGL14.EGL_NONE), 0)
                } catch (e: RuntimeException) {
                    Log.w(TAG, "window surface", e)
                    EGL14.EGL_NO_SURFACE
                }
                windowFor = s
            }
        }
        if (window == EGL14.EGL_NO_SURFACE) {
            VideoOut.drawing = false
            return
        }
        if (!EGL14.eglMakeCurrent(display, window, window, context)) {
            dropWindow()
            EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)
            return
        }
        if (!swapSet) {
            // (the default waits for the screen's refresh at every swap, which holds this thread (and the camera's
            // frames behind it) back; USB Camera-style apps show each frame as soon as it's ready)
            EGL14.eglSwapInterval(display, 0)
            swapSet = true
        }
        val size = IntArray(2)
        EGL14.eglQuerySurface(display, window, EGL14.EGL_WIDTH, size, 0)
        EGL14.eglQuerySurface(display, window, EGL14.EGL_HEIGHT, size, 1)
        draw(size[0], size[1], flip = false)
        val ok = EGL14.eglSwapBuffers(display, window)
        EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)
        if (ok) VideoOut.drawing = true else dropWindow()
    }

    private fun dropWindow() {
        if (window != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)
            EGL14.eglDestroySurface(display, window)
        }
        window = EGL14.EGL_NO_SURFACE
        windowFor = null
        swapSet = false
        VideoOut.drawing = false
    }

    /** A new frame from the decoder (GL thread): taken at once, drawn and copied only if asked. */
    private fun frame() {
        val st = texture2 ?: return
        try {
            st.updateTexImage()
        } catch (e: RuntimeException) {
            Log.w(TAG, "frame", e)
            return
        }
        st.getTransformMatrix(matrix)
        try {
            show()
        } catch (e: RuntimeException) {
            Log.w(TAG, "show", e)
            dropWindow()
        }
        // (a copy under way, threaded: taken if the GPU is done with it)
        if (pending != null) finishCopy(false)
        onFrame(object : Frame {
            override val async get() = es3

            override fun snapshot(): Snapshot = copy()

            override fun snapshotLater(done: (Snapshot?) -> Unit) {
                if (!es3 || pending != null) return super.snapshotLater(done)
                try {
                    startCopy(done)
                } catch (e: RuntimeException) {
                    Log.w(TAG, "copy", e)
                    pending = null
                    done(null)
                }
            }
        })
    }

    /** The current frame drawn into the off-screen picture (RGBA, upside down: see VERTEX). */
    private fun draw(w: Int = width, h: Int = height, flip: Boolean = true) {
        GLES20.glViewport(0, 0, w, h)
        GLES20.glUseProgram(program)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "flip"), if (flip) -1f else 1f)
        val pos = GLES20.glGetAttribLocation(program, "pos")
        GLES20.glEnableVertexAttribArray(pos)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "tex"), 1, false, matrix, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "picture"), 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** The current frame as RGBA, top row first (on the GL thread, from `onFrame`). */
    private fun copy(): Snapshot {
        draw()
        pixels.clear()
        GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
        val err = GLES20.glGetError()
        if (err != GLES20.GL_NO_ERROR) throw IllegalStateException("glReadPixels: $err")
        val out = ByteArray(width * height * 4)
        pixels.rewind()
        pixels.get(out)
        return snapshotOf(out)
    }

    private fun snapshotOf(out: ByteArray): Snapshot {
        val w = width
        val h = height
        return object : Snapshot {
            override val width = w
            override val height = h
            override fun rgba() = out.also { levels.apply(it, w, h) }
            override fun levels() = levels.shown
        }
    }

    /** Threaded: the frame drawn and its copy into the pixel buffer started; [done] gets it from [finishCopy]. */
    private fun startCopy(done: (Snapshot?) -> Unit) {
        draw()
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo)
        GLES30.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, 0)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        val err = GLES20.glGetError()
        if (err != GLES20.GL_NO_ERROR) throw IllegalStateException("glReadPixels: $err")
        fence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
        GLES20.glFlush()
        pending = done
        // (taken at the next frame, or here soon if the stream pauses)
        handler.postDelayed({ if (pending != null) finishCopy(true) }, COPY_CHECK_MS)
    }

    /**
     * Threaded: the copy taken from the pixel buffer once the GPU is done ([wait]: it may still wait
     * a little, when the stream gave no newer frame meanwhile).
     */
    private fun finishCopy(wait: Boolean) {
        val done = pending ?: return
        try {
            val r = GLES30.glClientWaitSync(fence, 0, if (wait) WAIT_NS else 0L)
            if (r == GLES30.GL_TIMEOUT_EXPIRED) {
                if (wait) handler.postDelayed({ if (pending != null) finishCopy(true) }, COPY_CHECK_MS)
                return
            }
            pending = null
            GLES30.glDeleteSync(fence)
            fence = 0L
            if (r == GLES30.GL_WAIT_FAILED) throw IllegalStateException("glClientWaitSync failed")
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo)
            val mapped = GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, width * height * 4, GLES30.GL_MAP_READ_BIT) as? ByteBuffer
            val out = if (mapped != null) ByteArray(width * height * 4).also { mapped.order(ByteOrder.nativeOrder()).get(it) } else null
            GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            done(out?.let { snapshotOf(it) })
        } catch (e: RuntimeException) {
            Log.w(TAG, "copy", e)
            pending = null
            done(null)
        }
    }

    fun stop() {
        handler.post {
            pending?.let { p ->
                pending = null
                p(null)
            }
            if (fence != 0L) GLES30.glDeleteSync(fence)
            fence = 0L
            if (pbo != 0) GLES30.glDeleteBuffers(1, intArrayOf(pbo), 0)
            pbo = 0
            if (display != EGL14.EGL_NO_DISPLAY) dropWindow()
            surface?.release()
            surface = null
            texture2?.release()
            texture2 = null
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
            display = EGL14.EGL_NO_DISPLAY
        }
        VideoOut.release = null
        VideoOut.drawing = false
        thread.quitSafely()
    }

    private fun program(vs: String, fs: String): Int {
        fun shader(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader: " + GLES20.glGetShaderInfoLog(s) }
            return s
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "program: " + GLES20.glGetProgramInfoLog(p) }
        return p
    }

    companion object {
        private const val TAG = "GlFrames"

        // EGL_KHR_create_context's EGL_OPENGL_ES3_BIT_KHR (not in EGL14)
        private const val EGL_OPENGL_ES3_BIT = 0x40

        /** Threaded: how soon a copy is looked at again without a newer frame, and how long it may then wait for the GPU. */
        private const val COPY_CHECK_MS = 8L
        private const val WAIT_NS = 2_000_000L

        // (drawn upside down for the copies, flip -1: glReadPixels gives the bottom row first, so the copy
        // comes out top row first; the right way up on the screen, flip 1)
        private const val VERTEX = """
            attribute vec2 pos;
            uniform mat4 tex;
            uniform float flip;
            varying vec2 uv;
            void main() {
                gl_Position = vec4(pos.x, pos.y * flip, 0.0, 1.0);
                uv = (tex * vec4((pos + 1.0) * 0.5, 0.0, 1.0)).xy;
            }
        """

        // The GPU turns the decoder's YUV into RGB (limited range to full); the stream's own levels are
        // stretched afterwards, on the reading thread ([Levels]: the PS5's, the Xbox's and a capture card's differ).
        private const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES picture;
            varying vec2 uv;
            void main() {
                vec3 c = texture2D(picture, uv).rgb;
                gl_FragColor = vec4(c, 1.0);
            }
        """
    }
}
