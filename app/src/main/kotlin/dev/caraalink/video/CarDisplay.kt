package dev.caraalink.video

import android.app.Presentation
import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import dev.caraalink.accessibility.HeadUnitServerAccessibilityService
import dev.caraalink.diagnostics.DiagnosticLogger
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager

/**
 * Owns what the car sees. One private virtual display (never seen by DeX)
 * renders into the encoder's surface and shows Android Auto, a status
 * screen, or -- mirror mode, ported from upstream CarAALink -- the phone
 * screen itself via a MediaProjection AUTO_MIRROR display drawn into the
 * mirror view's TextureView. All work happens on the main thread.
 */
class CarDisplay(
    private val context: Context,
    private val onOpenAa: () -> Unit,
    /** Mirror mode: the driver tapped the mirror view's exit button. */
    private val onExitMirror: () -> Unit = {},
    private val openLabel: Int = dev.caraalink.R.string.car_open_aa,
) {
    enum class Mode { STATUS, AA, MIRROR }

    private val main = Handler(Looper.getMainLooper())
    private val logger = DiagnosticLogger(context, "car-display")
    private var carDisplay: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var projection: MediaProjection? = null
    private var mirrorDisplay: VirtualDisplay? = null
    @Volatile var mode = Mode.STATUS
        private set
    /** Last status screen shown; stays put while Android Auto is on screen. */
    @Volatile var screen = CarScreen.STARTING
        private set
    private var touchDownAt = 0L

    // Mirror canvas is sized from the phone when (re)built; rebuild on a real
    // phone rotation so landscape content expands instead of letterboxing
    // smaller inside a fixed portrait canvas (upstream CarAALink logic).
    private var lastMirrorPortrait: Boolean? = null
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || mode != Mode.MIRROR) return
            val phone = phoneSize()
            val portrait = phone.y >= phone.x
            if (lastMirrorPortrait != null && lastMirrorPortrait == portrait) return
            lastMirrorPortrait = portrait
            main.post { showCurrent() }
        }
    }

    init {
        context.getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, main)
    }

    /** Point the car display at a (new) encoder surface of [w]x[h]. */
    fun attach(surface: Surface, w: Int, h: Int) = main.post {
        val dpi = (minOf(w, h) / 720f * 213).toInt().coerceIn(120, 320)
        val existing = carDisplay
        if (existing == null) {
            val dm = context.getSystemService(DisplayManager::class.java)
            carDisplay = dm.createVirtualDisplay("CarAALink", w, h, dpi, surface, 0)
            if (carDisplay == null) logger.log("createVirtualDisplay returned null -- the car gets no picture")
        } else {
            existing.resize(w, h, dpi)
            existing.surface = surface
        }
        showCurrent()
    }

    fun showStatus(screen: CarScreen) = main.post {
        this.screen = screen
        mode = Mode.STATUS
        showCurrent()
    }

    fun hasProjection() = projection != null

    fun setProjection(p: MediaProjection, showMirrorNow: Boolean) = main.post {
        projection?.stop()
        mirrorDisplay?.release()
        mirrorDisplay = null
        projection = p
        if (showMirrorNow) {
            mode = Mode.MIRROR
            showCurrent()
        }
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                main.post {
                    if (projection === p) {
                        projection = null
                        mirrorDisplay?.release()
                        mirrorDisplay = null
                        if (mode == Mode.MIRROR) {
                            mode = Mode.STATUS
                            screen = CarScreen.CLOSED
                            showCurrent()
                        }
                    }
                }
            }
        }, main)
    }

    /** Returns false when there's no screen-capture permission yet. */
    fun showMirror(): Boolean {
        if (projection == null) return false
        main.post {
            mode = Mode.MIRROR
            showCurrent()
        }
        return true
    }

    /** Leaves mirror for real: stops capture instead of just hiding it. */
    fun stopMirror() = main.post {
        if (mode == Mode.MIRROR) {
            projection?.stop()
            projection = null
            mirrorDisplay?.release()
            mirrorDisplay = null
        }
    }

    /**
     * Shows a live Android Auto session at [videoWidth]x[videoHeight] (the
     * resolution actually negotiated with the phone -- see
     * AaServiceDiscovery.configFromSettings()). [onSurface]/[onTouch] wire
     * the decoder and touch forwarding; the caller (CarSession) owns the
     * actual AaSessionProbe/AaVideoDecoder/AaAudioPlayer.
     */
    fun showAa(
        videoWidth: Int,
        videoHeight: Int,
        widthMargin: Int = 0,
        heightMargin: Int = 0,
        onSurface: (Surface?) -> Unit,
        onTouch: (pointers: List<Triple<Int, Int, Int>>, actionIndex: Int, action: Int) -> Unit,
    ) = main.post {
        aaVideoSize = videoWidth to videoHeight
        aaMargin = widthMargin to heightMargin
        aaOnSurface = onSurface
        aaOnTouch = onTouch
        mode = Mode.AA
        showCurrent()
    }

    private var aaVideoSize: Pair<Int, Int>? = null
    private var aaMargin: Pair<Int, Int> = 0 to 0
    private var aaOnSurface: ((Surface?) -> Unit)? = null
    private var aaOnTouch: ((pointers: List<Triple<Int, Int, Int>>, actionIndex: Int, action: Int) -> Unit)? = null

    private fun showCurrent() {
        val display = carDisplay?.display ?: return
        presentation?.dismiss()
        presentation = try {
            when {
                mode == Mode.MIRROR && projection != null -> mirrorPresentation(display)
                mode == Mode.AA && aaVideoSize != null -> aaPresentation(display)
                else -> {
                    mode = Mode.STATUS
                    CarStatusPresentation(context, display, screen, onOpenAa, openLabel)
                }
            }.also { it.show() }
        } catch (e: WindowManager.InvalidDisplayException) {
            logger.log("presentation failed: $e")
            null
        }
    }

    private fun aaPresentation(display: Display): Presentation {
        val (w, h) = aaVideoSize!!
        val (wm, hm) = aaMargin
        return AaCarPresentation(
            context, display, w, h, wm, hm,
            onSurface = { s -> aaOnSurface?.invoke(s) },
            onTouch = { pointers, actionIndex, action -> aaOnTouch?.invoke(pointers, actionIndex, action) },
        )
    }

    private fun mirrorPresentation(display: Display): Presentation {
        val phone = phoneSize()
        lastMirrorPortrait = phone.y >= phone.x
        // Half resolution is plenty for a 720p-tall car screen and halves encoder load.
        val mw = phone.x / 2
        val mh = phone.y / 2
        return MirrorPresentation(
            context, display, mw, mh,
            onBack = { HeadUnitServerAccessibilityService.instance?.backOnPhone() },
            onExit = onExitMirror,
            onSurface = { s -> attachMirror(s, mw, mh) },
            onPhoneStroke = { x1, y1, x2, y2, ms -> replayOnPhone(x1, y1, x2, y2, ms) },
        )
    }

    private fun attachMirror(surface: Surface?, w: Int, h: Int) {
        val p = projection ?: return
        val dpi = context.resources.displayMetrics.densityDpi / 2
        val existing = mirrorDisplay
        if (existing != null) {
            existing.resize(w, h, dpi)
            existing.surface = surface
            return
        }
        if (surface == null) return
        // One createVirtualDisplay per projection on Android 14+, so keep it and swap surfaces.
        // AUTO_MIRROR = a copy of the phone screen, not a second display (no DeX).
        mirrorDisplay = p.createVirtualDisplay(
            "CarAALink-mirror", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null,
        )
    }

    private fun replayOnPhone(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long) {
        val a11y = HeadUnitServerAccessibilityService.instance ?: run {
            logger.log("mirror touch dropped: accessibility service is off")
            return
        }
        val phone = phoneSize()
        a11y.dispatchStroke(x1 * phone.x, y1 * phone.y, x2 * phone.x, y2 * phone.y, ms)
    }

    @Suppress("DEPRECATION")
    private fun phoneSize(): Point {
        val d = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        return Point().also { d.getRealSize(it) }
    }

    /** Car touch in car-display pixels, delivered to whatever is on screen. */
    fun touch(action: Int, x: Float, y: Float) = main.post {
        val view = presentation?.window?.decorView ?: return@post
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) touchDownAt = now
        val ev = MotionEvent.obtain(touchDownAt, now, action, x, y, 0)
        view.dispatchTouchEvent(ev)
        ev.recycle()
    }

    /** Draws the current screen again, so a still picture still gives the encoder a fresh frame. */
    fun redraw() = main.post { presentation?.window?.decorView?.invalidate() }

    fun release() = main.post {
        context.getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        presentation?.dismiss()
        presentation = null
        carDisplay?.release()
        carDisplay = null
        mirrorDisplay?.release()
        mirrorDisplay = null
        projection?.stop()
        projection = null
    }
}
