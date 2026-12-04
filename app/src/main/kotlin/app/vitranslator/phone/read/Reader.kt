package app.vitranslator.phone.read

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import app.vitranslator.phone.core.Core
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Reads the game: of the frames offered (as fast as they come), takes one whenever the core is
 * ready for the next (it sets the pace, about 4 a second), and gives it to the core, which crops
 * its areas and has ML Kit read them. A frame offered while the last one is still being read, or
 * too early, is skipped at once, so the stream never waits for the reading.
 */
class Reader(private val core: Core) {
    /** The system's power service, for its thermal status (set by the service that reads). */
    @Volatile
    var power: android.os.PowerManager? = null

    // (above the default priority: with the screen off the system gives the app's threads less of
    // the CPU, and the reading is what the translations wait for)
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(urgent(r), "reader").apply { isDaemon = true } }
    private val busy = AtomicBoolean(false)

    @Volatile
    private var nextAt = 0L

    /** For the screen: frames seen, frames read, and how long the last reading took. */
    @Volatile
    var offered = 0L
        private set

    @Volatile
    var read = 0L
        private set

    @Volatile
    var lastMs = 0L
        private set

    @Volatile
    var frameSize = ""
        private set

    /** The stream's black and white the last frame was stretched from (Levels), e.g. "32-228"; "" when none. */
    @Volatile
    var levels = ""
        private set

    /** The last frame read, whole (RGBA, width, height): what a snapshot translates. */
    @Volatile
    var last: Triple<ByteArray, Int, Int>? = null
        private set

    /** The screen's preview, while it shows one: gets a small copy of each frame read (on the reading thread). */
    @Volatile
    var preview: ((Bitmap) -> Unit)? = null

    /** The stream's options (set by the service before the stream starts). */
    @Volatile
    var options = StreamOptions()

    internal var tracePhoneScreen = false

    /** frames the preview was given (the stream line's "shown") */
    @Volatile
    var shown = 0L
        private set

    /**
     * The producer shows its frames on the preview itself ([offerPreview], the capture card's USB
     * driver): the reading's frames, a few a second, don't go to it as well.
     */
    @Volatile
    var livePreview = false

    /**
     * the live preview's own thread, and when it last took a frame. It runs below the reading's
     * priority: a 1080p JPEG decoded up to 30 times a second competes with the reading (its own
     * decode and ML Kit) for the processor, and the translation comes first (1.3.7 and 1.3.8: with
     * the picture full screen at 1080p, the reading fell behind and the translations stopped).
     */
    // (two at once: a 1080p JPEG takes ~40-50 ms to decode on a mid-range phone, so one thread at a time
    // showed 20-25 pictures a second full screen, a capture card's 60 notwithstanding; two keep up with 30)
    private val liveWorker by lazy {
        Executors.newFixedThreadPool(LIVE_THREADS) { r ->
            Thread({
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT + LIVE_NICE)
                } catch (_: Exception) {
                }
                r.run()
            }, "reader-live").apply { isDaemon = true }
        }
    }
    /** preview pictures being made now (up to [LIVE_THREADS]) */
    private val liveInFlight = AtomicInteger(0)

    /** each preview picture's number, in the order its frame came; the newest one put on screen (an older one finished later is dropped) */
    private val liveSeq = AtomicLong(0)
    private val liveShownSeq = AtomicLong(0)

    @Volatile
    private var liveAt = 0L

    /** when the last preview picture was handed to the screen and not yet put up there (0: none waiting) */
    @Volatile
    private var liveHandedAt = 0L

    /** The preview's own thread (the threaded stream option): the reading doesn't wait for the preview's picture. */
    private val previewWorker by lazy { Executors.newSingleThreadExecutor { r -> Thread(r, "reader-preview").apply { isDaemon = true } } }
    private val previewBusy = AtomicBoolean(false)

    /** Advisory check for pull sources, so they can leave their overlay visible while the reader waits. */
    internal fun readyForFrame(): Boolean = !busy.get() && SystemClock.elapsedRealtime() >= nextAt

    /**
     * A new frame (on the producer's thread). True when it was taken: it was copied before this
     * returns, so the producer can let the frame go either way.
     */
    fun offer(frame: Frame): Boolean {
        if (!reserve()) return false
        if (options.threaded) {
            // (the producer's copy may come later, from another thread: Frame.snapshotLater)
            frame.snapshotLater { snap -> if (snap == null) cancel() else deliver(snap) }
            return true
        }
        val snap = try {
            frame.snapshot()
        } catch (e: RuntimeException) {
            Log.w(TAG, "copy failed", e)
            cancel()
            return false
        }
        deliver(snap)
        return true
    }

    /** A frame is there (on the producer's thread): true when the reader takes it, and then exactly one [deliver] or [cancel] follows. */
    private fun reserve(): Boolean {
        offered++
        val now = SystemClock.elapsedRealtime()
        if (now < nextAt) return false
        return busy.compareAndSet(false, true)
    }

    /** The frame [reserve] took could not be copied after all. */
    private fun cancel() {
        busy.set(false)
    }

    /** The picture of the frame [reserve] took: read on the reading thread. */
    private fun deliver(snap: Snapshot) {
        val opts = options
        worker.execute {
            try {
                val start = SystemClock.elapsedRealtime()
                frameSize = "${snap.width}x${snap.height}"
                val rgba = snap.rgba()
                last = Triple(rgba, snap.width, snap.height)
                levels = snap.levels()
                // (not while the stream draws its video on screen itself: app.vitranslator.phone.ps.VideoOut)
                if (!livePreview && !app.vitranslator.phone.ps.VideoOut.drawing) preview?.let { show -> if (opts.threaded) previewLater(rgba, snap.width, snap.height, show) else small(rgba, snap.width, snap.height)?.let { shown++; show(it) } }
                if (tracePhoneScreen) android.os.Trace.beginSection("Phone Screen RustCore frame")
                val wait = try {
                    core.processFrame(rgba, snap.width, snap.height)
                } finally {
                    if (tracePhoneScreen) android.os.Trace.endSection()
                }
                lastMs = SystemClock.elapsedRealtime() - start
                // (a hot phone reads less often: see heatFactor; the stream's read rate, when set, is the most)
                nextAt = start + maxOf((wait.coerceIn(0, 2000) * heatFactor()).coerceAtMost(4000), opts.readIntervalMs)
                read++
            } catch (e: Exception) {
                Log.w(TAG, "reading failed", e)
                nextAt = SystemClock.elapsedRealtime() + 1000
            } finally {
                busy.set(false)
            }
        }
    }

    /**
     * A frame for the preview only, up to [LIVE_MS] apart (on the producer's thread), while a
     * preview is on screen: [copy] takes what the picture needs while the frame is still there, and
     * what it returns makes the picture on the preview's own thread. One still being made: this
     * frame is skipped, so the stream never waits for the preview.
     */
    fun offerPreview(copy: () -> () -> Bitmap?) {
        val show = preview ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - liveAt < LIVE_MS) return
        // (the screen hasn't put up the last one yet: no new one, so the main thread never has a queue
        // of pictures to draw, and the few bitmaps the pictures are made in are never drawn while reused)
        val handed = liveHandedAt
        if (handed != 0L && now - handed < LIVE_WAIT_MS) return
        if (liveInFlight.incrementAndGet() > LIVE_THREADS) {
            liveInFlight.decrementAndGet()
            return
        }
        liveAt = now
        val seq = liveSeq.incrementAndGet()
        val make = try {
            copy()
        } catch (e: RuntimeException) {
            liveInFlight.decrementAndGet()
            return
        }
        liveWorker.execute {
            try {
                make()?.let { pic ->
                    // (in order: a picture finished after a newer one was shown isn't put up)
                    var last = liveShownSeq.get()
                    while (seq > last && !liveShownSeq.compareAndSet(last, seq)) last = liveShownSeq.get()
                    if (seq > last) {
                        shown++
                        liveHandedAt = SystemClock.elapsedRealtime()
                        show(pic)
                    }
                }
            } catch (e: RuntimeException) {
                Log.w(TAG, "preview failed", e)
            } finally {
                liveInFlight.decrementAndGet()
            }
        }
    }

    /** The screen put up the last picture [offerPreview] gave it (on the main thread): the next one may come. */
    fun previewDrawn() {
        liveHandedAt = 0L
    }

    /** The preview's picture on its own thread; one still being made: this one is skipped (the next reading brings another). */
    private fun previewLater(rgba: ByteArray, w: Int, h: Int, show: (Bitmap) -> Unit) {
        if (!previewBusy.compareAndSet(false, true)) return
        previewWorker.execute {
            try {
                small(rgba, w, h)?.let {
                    shown++
                    show(it)
                }
            } finally {
                previewBusy.set(false)
            }
        }
    }

    /**
     * How much longer to wait between readings while the phone is hot (Android 10+): the system's
     * thermal status, 1 when cool, 2 when warm, 4 when it's throttling hard. Reading slower lets
     * it cool down instead of the system slowing everything (the stream too).
     */
    private fun heatFactor(): Long {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return 1
        val status = power?.currentThermalStatus ?: return 1
        return when {
            status >= android.os.PowerManager.THERMAL_STATUS_SEVERE -> 4
            status >= android.os.PowerManager.THERMAL_STATUS_MODERATE -> 2
            else -> 1
        }
    }

    /** The picture stopped (the stream ended). */
    fun noPicture() {
        worker.execute {
            try {
                core.noPicture()
            } catch (e: Exception) {
                Log.w(TAG, "noPicture", e)
            }
        }
    }

    fun close() {
        noPicture()
        worker.shutdown()
        if (options.threaded) previewWorker.shutdown()
        if (livePreview) liveWorker.shutdown()
    }

    companion object {
        private const val TAG = "Reader"

        /** [r] at the display's thread priority (a stream's threads: as the system's own video players). */
        fun urgent(r: Runnable) = Runnable {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
            } catch (e: Exception) {
                // (refused: the default priority)
            }
            r.run()
        }

        /** the live preview's pace: up to 30 frames a second */
        private const val LIVE_MS = 33L

        /** preview pictures made at once (see liveWorker) */
        const val LIVE_THREADS = 2

        /** how long a preview picture handed to the screen is waited for before the next one is made anyway */
        private const val LIVE_WAIT_MS = 500L

        /** the live preview thread's niceness over the reading's (higher: less of the processor when both want it) */
        private const val LIVE_NICE = 4

        /** the Play tab's preview: 960 pixels wide is plenty for it */
        const val PREVIEW_WIDTH = 960

        /** how wide the preview's picture may be: [PREVIEW_WIDTH], or the screen's width while the picture is full screen */
        @Volatile
        var previewWidth = PREVIEW_WIDTH

        /** The frame at most [previewWidth] pixels wide, for the preview. */
        fun small(rgba: ByteArray, w: Int, h: Int): Bitmap? = try {
            val full = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(ByteBuffer.wrap(rgba))
            val most = previewWidth
            if (w <= most) full else Bitmap.createScaledBitmap(full, most, most * h / w, true).also { full.recycle() }
        } catch (e: RuntimeException) {
            null
        }
    }
}
