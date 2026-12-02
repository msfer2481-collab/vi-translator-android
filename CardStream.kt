package app.vitranslator.phone.card

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import app.vitranslator.phone.BuildConfig
import app.vitranslator.phone.ps.GlFrames
import app.vitranslator.phone.read.Levels
import app.vitranslator.phone.read.Reader
import app.vitranslator.phone.ui.T

/**
 * A USB capture card as the picture source: the console's HDMI goes into the card (most cards pass
 * the picture on to the TV), the card's USB into the phone. Phones that support USB cameras (UVC:
 * many on Android 14 and later) list the card as an external camera, opened here with Android's
 * camera API: the first choice. Others see the card only as a USB device (UsbCards): it is then
 * read with the app's own USB video driver (UvcStream: libuvc over libusb), after the user allows
 * the app to use it. Setup › Source can also choose one of the two ([driver]).
 *
 * The card's picture goes through the GPU (GlFrames, as the PS5's): the camera draws into a
 * texture whatever format the card sends (MJPEG or YUY2, decoded by the phone), and a frame is read
 * as plain RGBA, so no frame layout is assumed.
 */
class CardStream(private val ctx: Context, private val reader: Reader, private val listener: (State, String?) -> Unit) {
    /** WAITING: not streaming for now (the card unplugged, waited for), with what to do in the detail */
    enum class State { STREAMING, WAITING, ENDED, FAILED }

    private val thread = HandlerThread("card").apply { start() }
    private val handler = Handler(thread.looper)
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var gl: GlFrames? = null
    private var uvc: UvcStream? = null
    private var driver = DRIVER_AUTO
    private var big = false

    @Volatile
    private var stopped = false

    /** frames the card gave (all of them, read or not) */
    @Volatile
    var frames = 0L
        private set

    /** the size the card sends, once open ("1920x1080") */
    @Volatile
    var size: String? = null
        private set

    /**
     * Opens the card, at 1080p (or with [big], its largest picture up to 4K). A card just plugged in
     * may take a moment to be listed as a camera: waited for a few seconds. Then, with [driver]
     * DRIVER_AUTO, a card seen only over USB is read with the app's USB video driver (DRIVER_USB:
     * that one at once; DRIVER_CAMERA: never).
     */
    fun start(big: Boolean, driver: String = DRIVER_AUTO) {
        this.big = big
        this.driver = driver
        if (driver == DRIVER_USB) {
            handler.post { startUsb(big) }
            return
        }
        val id = find(ctx)
        if (id != null) {
            handler.post { open(id, big) }
            return
        }
        // (a phone that doesn't say it has USB cameras, with a USB video device plugged in: no camera to wait for)
        if (driver == DRIVER_AUTO && !supported(ctx) && UsbCards.devices(ctx).any { UsbCards.isVideo(it) }) {
            handler.post { startUsb(big) }
            return
        }
        val cm = ctx.getSystemService(CameraManager::class.java)
        var done = false
        val wait = object : CameraManager.AvailabilityCallback() {
            override fun onCameraAvailable(cameraId: String) {
                if (done || stopped || !isExternal(cm, cameraId)) return
                done = true
                cm.unregisterAvailabilityCallback(this)
                open(cameraId, big)
            }
        }
        try {
            cm.registerAvailabilityCallback(wait, handler)
        } catch (e: Exception) {
            Log.w(TAG, "cameras", e)
        }
        handler.postDelayed({
            if (done) return@postDelayed
            done = true
            try {
                cm.unregisterAvailabilityCallback(wait)
            } catch (_: Exception) {
            }
            if (stopped) return@postDelayed
            val st = UsbCards.check(ctx)
            Log.i(TAG, "no card as a camera: ${st.kind} ${st.name ?: ""} ${st.device?.let { UsbCards.transferOf(it) } ?: ""}")
            if (driver == DRIVER_AUTO && (st.kind == UsbCards.Kind.USB_NOT_CAMERA || st.kind == UsbCards.Kind.USB_NEEDS_PERMISSION)) startUsb(big)
            else listener(State.FAILED, app.vitranslator.phone.ui.CardText.failure(st, driver))
        }, WAIT_MS)
    }

    /** The card seen over USB, read with the app's own USB video driver once the user allows it. */
    private fun startUsb(big: Boolean) {
        if (stopped) return
        val d = UsbCards.devices(ctx).firstOrNull { UsbCards.isVideo(it) }
        if (d == null) {
            listener(State.FAILED, app.vitranslator.phone.ui.CardText.failure(UsbCards.check(ctx), DRIVER_USB))
            return
        }
        if (!UvcNative.available) {
            listener(State.FAILED, T("this build has no USB video driver"))
            return
        }
        Log.i(TAG, "reading ${UsbCards.nameOf(d)} with the USB video driver")
        listener(State.WAITING, T("Reading {name} with the app's USB video driver…", "name" to UsbCards.nameOf(d)))
        UsbCards.requestPermission(ctx, d) { granted ->
            if (stopped) return@requestPermission
            if (!granted) {
                listener(State.FAILED, T("USB access to the capture card wasn't allowed: start again and allow it when Android asks"))
                return@requestPermission
            }
            if (uvc != null) return@requestPermission
            uvc = UvcStream(ctx, reader, big) { state, detail ->
                if (state == State.STREAMING) size = uvcSize()
                listener(state, detail)
            }.also { it.start(d) }
        }
    }

    private fun uvcSize() = uvc?.size

    /**
     * The card as a camera failed (it didn't open, or opened and sent no picture): with DRIVER_AUTO
     * and the card seen over USB, the app's USB video driver is tried next; else it's said.
     */
    private fun cameraFailed(msg: String) {
        if (stopped || uvc != null) return
        closeCamera()
        val usbCard = UsbCards.devices(ctx).any { UsbCards.isVideo(it) }
        val next = driver == DRIVER_AUTO && usbCard
        Log.w(TAG, "as a camera: $msg" + if (next) "; now the USB video driver" else "")
        if (next) startUsb(big) else listener(State.FAILED, msg)
    }

    private fun closeCamera() {
        try {
            session?.close()
        } catch (_: Exception) {
        }
        session = null
        try {
            camera?.close()
        } catch (_: Exception) {
        }
        camera = null
        gl?.stop()
        gl = null
        size = null
    }

    /** No frame since the camera was opened: the card sends nothing that way. */
    private fun checkFirstFrame(c: CameraDevice) {
        if (stopped || camera !== c || frames > 0) return
        cameraFailed(T("the capture card opened as a camera but sent no picture: is the console on, and its HDMI plugged into the card's HDMI in? (Or choose the app's USB driver in Source.)"))
    }

    @SuppressLint("MissingPermission") // (asked for before translating starts: MainActivity)
    private fun open(id: String, big: Boolean) {
        if (stopped) return
        listener(State.WAITING, T("Opening the capture card as a camera…"))
        val cm = ctx.getSystemService(CameraManager::class.java)
        val map = cm.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        val pick = best(sizes, big) { s ->
            val d = map?.getOutputMinFrameDuration(SurfaceTexture::class.java, s) ?: 0L
            if (d > 0) 1e9 / d else 30.0
        }
        if (pick == null) {
            cameraFailed(T("the capture card offers no picture size"))
            return
        }
        size = "${pick.width}x${pick.height}"
        val fpsRange = try {
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.maxWithOrNull(compareBy({ it.upper }, { it.lower }))
        } catch (_: Exception) {
            null
        }
        Log.i(TAG, "card $id: $size of ${sizes.joinToString { "${it.width}x${it.height}" }}, fps range $fpsRange")
        val frames = GlFrames(pick.width, pick.height, threaded = true, levels = Levels.card()) { frame ->
            // (the first frame: streaming now; until then it's only open)
            if (this.frames++ == 0L) handler.post { if (!stopped && uvc == null) listener(State.STREAMING, null) }
            try {
                reader.offer(frame)
            } catch (e: RuntimeException) {
                Log.w(TAG, "frame", e)
            }
        }
        val surface = if (frames.start()) frames.surface else null
        if (surface == null) {
            frames.stop()
            listener(State.FAILED, T("video: the phone's GPU could not be used"))
            return
        }
        gl = frames
        try {
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(c: CameraDevice) {
                    if (stopped) {
                        c.close()
                        return
                    }
                    camera = c
                    @Suppress("DEPRECATION")
                    c.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            if (stopped) return
                            session = s
                            try {
                                val req = c.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                    addTarget(surface)
                                    // (without it the camera may settle for a low or varying rate: the highest, steadiest one the card lists)
                                    fpsRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                                }
                                s.setRepeatingRequest(req.build(), null, handler)
                                handler.postDelayed({ checkFirstFrame(c) }, FIRST_FRAME_MS)
                            } catch (e: Exception) {
                                Log.w(TAG, "request", e)
                                cameraFailed(T("the capture card could not start: {error}", "error" to (e.message ?: e.javaClass.simpleName)))
                            }
                        }

                        override fun onConfigureFailed(s: CameraCaptureSession) {
                            cameraFailed(T("the capture card could not start (its picture size isn't accepted)"))
                        }
                    }, handler)
                }

                override fun onDisconnected(c: CameraDevice) {
                    c.close()
                    if (camera === c) camera = null
                    if (!stopped && uvc == null) listener(State.ENDED, T("the capture card was unplugged"))
                }

                override fun onError(c: CameraDevice, error: Int) {
                    c.close()
                    if (camera === c) camera = null
                    // (before its first frame the camera way doesn't work: the USB driver, in Automatic)
                    val msg = T("the capture card stopped (error {error}; is another app using it?)", "error" to error)
                    if (this@CardStream.frames == 0L) cameraFailed(msg) else if (!stopped && uvc == null) listener(State.FAILED, msg)
                }
            }, handler)
        } catch (e: Exception) {
            Log.w(TAG, "open", e)
            cameraFailed(T("the capture card could not be opened: {error}", "error" to (e.message ?: e.javaClass.simpleName)))
        }
    }

    fun stop() {
        stopped = true
        uvc?.stop()
        uvc = null
        handler.post {
            closeCamera()
            thread.quitSafely()
        }
    }

    companion object {
        private const val TAG = "CardStream"

        /** Setup › Source's choice of how the card is read: the camera first, then the app's USB driver */
        const val DRIVER_AUTO = "auto"

        /** only as a camera (Android's) */
        const val DRIVER_CAMERA = "camera"

        /** only with the app's own USB video driver */
        const val DRIVER_USB = "usb"

        /** how long a card plugged in may take to be listed as a camera */
        private const val WAIT_MS = 4000L

        /** how long the card opened as a camera may take to send its first frame (then the USB driver, in Automatic) */
        private const val FIRST_FRAME_MS = 5000L

        /**
         * The phone says it supports USB cameras. Only a hint: some phones list a card as a camera
         * without saying so, and many that don't see it over USB (UsbCards), so it never refuses a card.
         */
        fun supported(ctx: Context) = ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_EXTERNAL)

        private fun isExternal(cm: CameraManager, id: String) = try {
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_EXTERNAL
        } catch (_: Exception) {
            false
        }

        /**
         * The card plugged in now: the first external camera. (In a debug build with none, the first
         * camera, to try the rest of the way on the emulator's camera.)
         */
        fun find(ctx: Context): String? {
            val cm = ctx.getSystemService(CameraManager::class.java)
            val ids = try {
                cm.cameraIdList.toList()
            } catch (e: Exception) {
                Log.w(TAG, "cameras", e)
                return null
            }
            return ids.firstOrNull { isExternal(cm, it) } ?: if (BuildConfig.DEBUG) ids.firstOrNull() else null
        }

        /**
         * The size to stream, as the desktop picks the card's format (device.rs format_score): the
         * largest up to 1920x1080 (or with [big] up to 3840x2160; larger ones count less), then the
         * highest frame rate up to 60.
         */
        fun best(sizes: List<Size>, big: Boolean, fps: (Size) -> Double): Size? {
            val most = if (big) 3840L * 2160 else 1920L * 1080
            return sizes.maxByOrNull { s ->
                val area = s.width.toLong() * s.height
                val sizeScore = if (area <= most) area else most - (area - most) / 4
                sizeScore * 1000 + (fps(s).coerceAtMost(60.0) * 10).toLong()
            }
        }
    }
}
