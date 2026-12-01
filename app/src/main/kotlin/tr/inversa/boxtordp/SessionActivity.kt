// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Point
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.system.Os
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import kotlin.math.roundToInt

/**
 * The remote desktop itself: one full screen surface, and as little of ours on top of it as the job
 * allows. Connection parameters arrive as intent extras - from a saved profile ([intentFor]) or
 * straight from adb, which is what the test loop in DENEME.md uses.
 *
 * What this screen owns beyond drawing:
 *  - the session's life: a clean logoff goes quietly back to the connection screen, a drop is
 *    reconnected, and a background session is cut after the configured time.
 *  - the certificate question, the one thing FreeRDP blocks on waiting for a person.
 *  - the hidden session bar.
 */
class SessionActivity : Activity(), SurfaceHolder.Callback, Native.Listener, SessionBar.Actions {

    /**
     * The session bar and status are our menus, so they follow the menu size too. The Windows
     * desktop does not: it is drawn in physical pixels (getRealSize), which a density override
     * leaves alone. Never recreate() this activity for a size change - that would drop the session;
     * the new size applies the next time Android creates this screen.
     */
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        UiScale.attach(this, base)
    }

    private class RemotePointer(val bitmap: Bitmap, val hotX: Int, val hotY: Int) {
        val icon: PointerIcon by lazy { PointerIcon.create(bitmap, hotX.toFloat(), hotY.toFloat()) }
    }

    private lateinit var root: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private var bar: SessionBar? = null
    private var status: SessionStatus? = null
    private val nullIcon by lazy { PointerIcon.getSystemIcon(this, PointerIcon.TYPE_NULL) }
    private var handle = 0L
    private var desktopWidth = 0
    private var desktopHeight = 0

    private val handler = Handler(Looper.getMainLooper())

    /** Connected and drawing; the only time a tile picture is worth taking (Thumbnails). */
    private var desktopShowing = false
    private val thumbnailTick = object : Runnable {
        override fun run() {
            takeThumbnail()
            handler.postDelayed(this, THUMBNAIL_EVERY_MS)
        }
    }

    // ---- session life
    /** The extras this session connects with; reused unchanged for every reconnect. */
    private var sessionIntent: Intent? = null
    private var profileId: String? = null
    /** Started by the box rather than by a person: it keeps trying instead of giving up. */
    private var autoStarted = false
    private var hadConnected = false
    /** The user asked for this to end. Whatever FreeRDP says after that is noise. */
    private var leaving = false
    /** Set while an old session is torn down, so its parting callbacks are not acted on. */
    private var ignoreCallbacks = false
    private var attempt = 0
    private var pendingReconnect: Runnable? = null
    private var backgroundCut: Runnable? = null
    private var certificateRefused = false

    // throughput sampling, only while a session is up (see Net)
    private var meter: Net.Meter? = null
    private var meterTick: Runnable? = null

    // remote pointer shapes, keyed by the native pointer; touched from the FreeRDP thread
    private val pointers = HashMap<Long, RemotePointer>()
    private var currentPointer: RemotePointer? = null

    // "native" (default again since 0.38): the client composites the cursor into the surface - it
    // then moves only as fast as the screen is redrawn (6l), but it is the one way that has been
    // seen working on the box. "layer" (0.31-0.37 default): the Windows cursor is a view of its own
    // over the surface, moved by the local mouse (CursorLayer) - it never showed on the box and
    // the 0.32 diagnosis was never run, so it stays behind "--es cursor layer" until it has been. In both the system pointer is hidden once, since
    // changing the system PointerIcon makes the Google TV arrow flash.
    // "system": Android PointerIcon per shape.
    private var cursorMode = CURSOR_NATIVE
    private lateinit var cursorLayer: CursorLayer

    // 0.32 diagnosis: in 0.31 the layer showed no cursor at all. The first few shapes, show/hide
    // decisions and mouse moves of a session go to rdpperf.log with the layer's state.
    @Volatile private var cursorShapesLogged = 0
    private var cursorEventsLogged = 0
    private var cursorMoveLogged = false

    // folders currently redirected to the server, keyed by their /storage/<uuid> path
    private val redirected = HashMap<String, Storage.Volume>()
    private var storageWatcher: StorageWatcher? = null
    private var drivesEnabled = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.setBackgroundColor(Color.BLACK)

        surfaceView = SurfaceView(this)
        surfaceView.isFocusable = true
        surfaceView.isFocusableInTouchMode = true
        surfaceView.holder.addCallback(this)

        // The surface used to be the content view on its own. It now sits at the bottom of a frame
        // so the session bar and the reconnect panel can be laid over it without a second window -
        // a second window would take the focus, and with it the key capture service.
        root = FrameLayout(this)
        root.addView(
            surfaceView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        // above the desktop, below the reconnect panel and the session bar that are added next
        cursorLayer = CursorLayer(this)
        root.addView(
            cursorLayer,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        setContentView(root)
        status = SessionStatus(this, root).also {
            it.onShown = { releaseSurfaceFocus() }
            it.onHidden = { takeSurfaceFocus() }
        }
        bar = SessionBar(this, root, this).also {
            it.onShown = { releaseSurfaceFocus() }
            it.onHidden = { takeSurfaceFocus() }
        }

        surfaceView.requestFocus()
        hideSystemBars()

        KeyForwarder.onSessionBarRequested = { bar?.toggle() }
        CertificateGate.prompt = { request, answer ->
            runOnUiThread { askAboutCertificate(request, answer) }
        }

        Native.listener = this
        Log.i(TAG, "FreeRDP build config:\n" + Native.nativeVersion())
        start(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // reopened from the launcher while a session is running: just come back to it
        if (intent.getStringExtra("host").isNullOrBlank() && handle != 0L) return
        setIntent(intent)
        cancelReconnect()
        stopSession { start(intent) }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        KeyForwarder.sessionInFront = hasFocus
        if (hasFocus) {
            hideSystemBars()
            // the service switches itself off whenever the session leaves the screen
            if (handle != 0L) ensureKeyCaptureService()
        } else {
            KeyForwarder.releaseAll()
        }
    }

    override fun onResume() {
        super.onResume()
        cancelBackgroundCut()
    }

    override fun onPause() {
        // the last look at the desktop before it leaves the screen; the surface is still there
        takeThumbnail()
        KeyForwarder.sessionInFront = false
        KeyForwarder.releaseAll()
        scheduleBackgroundCut()
        super.onPause()
    }

    override fun onDestroy() {
        leaving = true
        stopThumbnails()
        cancelReconnect()
        cancelBackgroundCut()
        KeyForwarder.onSessionBarRequested = null
        KeyForwarder.barVisible = false
        CertificateGate.prompt = null
        CertificateGate.abandon()
        storageWatcher?.stop()
        storageWatcher = null
        stopSession()
        Native.listener = null
        super.onDestroy()
    }

    /**
     * Targeting SDK 35 or higher forces the window edge-to-edge, and the systemUiVisibility flags
     * this used to rely on are deprecated. WindowInsetsController is the supported way from API 30
     * on; the old flags stay for API 26-29, which minSdk still allows.
     */
    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // redundant on Android 15+ (edge-to-edge is forced there), still needed on API 30-34
            @Suppress("DEPRECATION")
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.apply {
                hide(WindowInsets.Type.systemBars())
                // a stray swipe must not leave the bars on top of the session
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
        }
    }

    // ------------------------------------------------------------------ session life

    /** First connection of this screen: remembers what to reconnect with, then connects. */
    private fun start(intent: Intent) {
        sessionIntent = intent
        profileId = intent.getStringExtra(EXTRA_PROFILE_ID)
        autoStarted = intent.getBooleanExtra(EXTRA_AUTO, false)
        hadConnected = false
        attempt = 0
        certificateRefused = false
        leaving = false
        status?.hide()
        connect(intent)
    }

    override fun onConnected(width: Int, height: Int) {
        desktopWidth = width
        desktopHeight = height
        Log.i(TAG, "connected ${width}x$height")
        runOnUiThread {
            if (ignoreCallbacks) return@runOnUiThread
            hadConnected = true
            attempt = 0
            status?.hide()
            // first picture once the desktop has had a moment to draw, then now and then, so a
            // session that is killed rather than closed still leaves a recent one behind
            desktopShowing = true
            handler.removeCallbacks(thumbnailTick)
            handler.postDelayed(thumbnailTick, THUMBNAIL_FIRST_MS)
        }
    }

    private fun takeThumbnail() {
        val id = profileId ?: return
        if (id == QUICK_PROFILE_ID) return // nothing saved, no tile to put it on
        if (!desktopShowing || handle == 0L) return
        Thumbnails.capture(this, surfaceView, id, handler)
    }

    private fun stopThumbnails() {
        desktopShowing = false
        handler.removeCallbacks(thumbnailTick)
    }

    override fun onDisconnected(error: Int, info: Int, message: String) {
        Log.i(TAG, "disconnected: 0x${Integer.toHexString(error)} info 0x${Integer.toHexString(info)} $message")
        runOnUiThread {
            if (ignoreCallbacks) return@runOnUiThread
            handleDisconnect(error, info, message)
        }
    }

    /**
     * What happens when a session stops, in the order the product cares about:
     *
     *  - the user ended it: leave, no message.
     *  - Windows ended it (a logoff): go quietly back to the connection screen. "Quietly" is the
     *    requirement; a box that throws up a dialog after every logoff is a box nobody wants.
     *  - the certificate was refused, or the credentials are wrong: say so and stop. Trying the
     *    same password again forever only locks the account out.
     *  - anything else, which is everything a network does: reconnect.
     */
    private fun handleDisconnect(error: Int, info: Int, message: String) {
        // whatever is on the surface now is a logoff or an error screen, not the desktop
        stopThumbnails()
        if (leaving) {
            finish()
            return
        }

        bar?.hide()
        val reason = Rdp.describe(error, info, message)

        if (Rdp.endedCleanly(error, info)) {
            Native.nativeLog(TAG, "session ended by the server ($reason), back to the connection screen")
            leaving = true
            stopSession { finish() }
            return
        }

        if (certificateRefused) {
            stopSession { showFailure(getString(R.string.cert_refused)) }
            return
        }

        // A wrong or missing password: the connection screen asks for it (CredentialPrompt).
        // Never retried with the same one - that only locks the account out.
        val id = profileId
        if (Rdp.credentialsRejected(error) && id != null) {
            Native.nativeLog(TAG, "credentials rejected ($reason), asking on the connection screen")
            MainActivity.credentialsRejected = id
            leaving = true
            stopSession { finish() }
            return
        }

        if (!Rdp.worthRetrying(error, info)) {
            Native.nativeLog(TAG, "not reconnecting: $reason")
            stopSession { showFailure(reason) }
            return
        }

        // A person who just picked a connection is told quickly that it does not answer. A box that
        // started by itself has nobody to tell, and the server it waits for may still be booting.
        if (!hadConnected && !autoStarted && attempt >= MANUAL_ATTEMPTS) {
            Native.nativeLog(TAG, "giving up after $attempt attempts: $reason")
            stopSession { showFailure(reason) }
            return
        }

        stopSession { scheduleReconnect(reason) }
    }

    private fun scheduleReconnect(reason: String) {
        if (leaving || isFinishing) return
        attempt++
        val delay = (FIRST_RETRY_MS shl (attempt - 1).coerceAtMost(8)).coerceAtMost(MAX_RETRY_MS)
        Native.nativeLog(TAG, "reconnect attempt $attempt in ${delay}ms after: $reason")

        status?.working(
            getString(R.string.reconnecting),
            getString(R.string.reconnecting_detail, sessionLabel(), attempt),
            getString(R.string.back_to_list),
        ) { endSession() }

        val runnable = Runnable {
            pendingReconnect = null
            sessionIntent?.let { connect(it) }
        }
        pendingReconnect = runnable
        handler.postDelayed(runnable, delay)
    }

    private fun cancelReconnect() {
        pendingReconnect?.let { handler.removeCallbacks(it) }
        pendingReconnect = null
    }

    private fun showFailure(reason: String) {
        if (leaving || isFinishing) return
        status?.failed(
            getString(R.string.reconnect_failed),
            reason,
            getString(R.string.retry),
            {
                attempt = 0
                certificateRefused = false
                status?.hide()
                sessionIntent?.let { connect(it) }
            },
            getString(R.string.back_to_list),
        ) { endSession() }
    }

    private fun sessionLabel(): String =
        profile()?.label() ?: sessionIntent?.getStringExtra("host").orEmpty()

    /** The user is done with this session. */
    private fun endSession() {
        leaving = true
        cancelReconnect()
        stopSession { finish() }
    }

    /**
     * The session stays open while the app is in the background and the user comes back to it
     * untouched - that continuity comes from Windows, not from our process. This setting decides
     * how long the server should keep it waiting; the default is "as long as it likes".
     */
    private fun scheduleBackgroundCut() {
        cancelBackgroundCut()
        // Reading the settings also loads the store, which a session started straight from adb
        // would otherwise never have touched.
        ProfileStore.profiles(this)
        val minutes = ProfileStore.backgroundMinutes
        // Between reconnect attempts there is no handle, but there is still a session on the
        // server waiting to be picked up again - the timer is about that, not about our process.
        if (minutes <= 0 || (handle == 0L && pendingReconnect == null)) return
        val runnable = Runnable {
            backgroundCut = null
            Native.nativeLog(TAG, "session cut after $minutes minutes in the background")
            leaving = true
            cancelReconnect()
            stopSession { finish() }
        }
        backgroundCut = runnable
        handler.postDelayed(runnable, minutes * 60_000L)
    }

    private fun cancelBackgroundCut() {
        backgroundCut?.let { handler.removeCallbacks(it) }
        backgroundCut = null
    }

    // ------------------------------------------------------------------ connection

    private fun connect(intent: Intent) {
        val host = intent.getStringExtra("host")
        if (host.isNullOrBlank()) {
            Log.e(TAG, "no 'host' extra given, nothing to do. Start with: am start -n $packageName/${SessionActivity::class.java.name} --es host <ip> --es user <u> --es pass <p>")
            finish()
            return
        }

        @Suppress("DEPRECATION")
        val display = Point().also { windowManager.defaultDisplay.getRealSize(it) }
        val width = intent.getIntExtra("w", maxOf(display.x, display.y))
        val height = intent.getIntExtra("h", minOf(display.x, display.y))
        KeyForwarder.logKeys = intent.getBooleanExtra("logkeys", false)

        val args = ArrayList<String>()
        args += "boxtordp"
        args += "/v:$host" + (intent.getIntExtra("port", 0).takeIf { it > 0 }?.let { ":$it" } ?: "")
        intent.getStringExtra("user")?.let { args += "/u:$it" }
        intent.getStringExtra("pass")?.let { args += "/p:$it" }
        intent.getStringExtra("domain")?.let { args += "/d:$it" }
        args += "/size:${width}x$height"
        args += "/bpp:32"
        // Windows renders at this DPI, so text gets bigger *and* stays sharp - unlike dropping the
        // resolution, which just makes everything soft. On a television seen from three metres
        // that is the difference between readable and not.
        intent.getIntExtra("scale", 100).takeIf { it != 100 }?.let { args += "/scale:$it" }
        // The certificate is now checked and the user asked once per server. "--es cert ignore"
        // brings back the experiment's behaviour for a performance run that must not stop to ask.
        if ((intent.getStringExtra("cert") ?: "verify").lowercase() == "ignore") args += "/cert:ignore"
        args += "/network:" + (intent.getStringExtra("net") ?: "lan")
        args += "/kbd:layout:" + (intent.getStringExtra("kbd") ?: "0x0000041F")
        args += "/log-level:" + (intent.getStringExtra("log") ?: "INFO")
        args += "/log-filters:com.winpr.file:OFF"

        val gfx = when ((intent.getStringExtra("gfx") ?: "progressive").lowercase()) {
            "avc444" -> "AVC420:on,AVC444:on"
            "avc420" -> "AVC420:on,AVC444:off"
            "progressive" -> "progressive:on,AVC420:off,AVC444:off"
            "rfx" -> "RFX:on,AVC420:off,AVC444:off"
            "plain" -> "AVC420:off,AVC444:off"
            "off" -> null
            else -> "progressive:on,AVC420:off,AVC444:off"
        }
        if (gfx != null) {
            // Frame acknowledgements are RDP's flow control: the server waits for the client to
            // say it has dealt with a frame before getting far ahead. On this box a progressive
            // frame costs 8-14 ms to decode, so the acks are slow and the server throttles itself
            // - which is why only 14 Mbit/s flows over a link measured at 360 (6l).
            //
            // "ack off" tells the server to stop waiting. It may raise the frame rate, and it may
            // just as well fill the client with frames it cannot keep up with, which shows up as
            // a cursor that lags behind the hand. Both are worth measuring; neither is assumed.
            val suspendAcks = (intent.getStringExtra("ack") ?: "on").lowercase() == "off"
            args += "/gfx:$gfx" + if (suspendAcks) ",frame-ack:off" else ""
            if (suspendAcks) Log.i(TAG, "frame acknowledgements suspended")
        }

        // Decoder experiments (TASARIM.md 6m): "size", "sps", "aud", "amll", "nv12", "sw", "probe"
        // in any combination; "all" is the first three.
        // The native H.264 backend reads this when it makes a decoder; set every time so that a
        // session without the extra does not inherit an earlier one's.
        Os.setenv("BOXTORDP_H264FIX", (intent.getStringExtra("h264fix") ?: "none").lowercase(), true)
        val decoderReport = if (gfx?.contains("AVC420:on") == true) probeDecoders() else emptyList()

        if (intent.getBooleanExtra("sound", true)) args += "/sound:sys:opensles"

        intent.getStringExtra("extra")?.split(' ')?.filter { it.isNotBlank() }?.let { args += it }

        Log.i(TAG, "connecting: " + args.joinToString(" ") { if (it.startsWith("/p:")) "/p:***" else it })
        Log.i(TAG, "display ${display.x}x${display.y}, requesting ${width}x$height")

        val menuAnims = intent.getBooleanExtra("anim", false)
        val windowDrag = intent.getBooleanExtra("drag", false)
        Log.i(TAG, "menu/window animations=$menuAnims, show window contents while dragging=$windowDrag")

        cursorMode = when ((intent.getStringExtra("cursor") ?: CURSOR_NATIVE).lowercase()) {
            CURSOR_LAYER -> CURSOR_LAYER
            CURSOR_SYSTEM -> CURSOR_SYSTEM
            else -> CURSOR_NATIVE
        }
        val nativeCursor = cursorMode == CURSOR_NATIVE
        synchronized(pointers) { pointers.clear() }
        currentPointer = null
        cursorShapesLogged = 0
        cursorEventsLogged = 0
        cursorMoveLogged = false
        cursorLayer.debug = cursorMode == CURSOR_LAYER && intent.getBooleanExtra("cursorDebug", false)
        cursorLayer.clear()
        cursorLayer.scale = intent.getIntExtra("cursorScale", 100).coerceIn(50, 400) / 100f
        // the layer draws the cursor itself, so the system pointer goes for good right away
        setSystemPointer(if (cursorMode == CURSOR_LAYER) nullIcon else null)
        drivesEnabled = (intent.getStringExtra("drives") ?: "auto").lowercase() != "off"
        handle = Native.nativeStart(filesDir.absolutePath, args.toTypedArray(), menuAnims, windowDrag, nativeCursor, drivesEnabled)
        KeyForwarder.handle = handle
        if (handle == 0L) {
            Log.e(TAG, "nativeStart failed (bad arguments?)")
            finish()
            return
        }

        // On a reconnect the surface is already there and surfaceCreated will not come round again.
        surfaceView.holder.surface?.takeIf { it.isValid }?.let { Native.nativeSetSurface(handle, it) }

        decoderReport.forEach { Native.nativeLog(TAG, it) }
        Native.nativeLog(TAG, "cursor: $cursorMode, scale ${cursorLayer.scale}, debug ${cursorLayer.debug}")
        if (cursorMode == CURSOR_LAYER) logCursorLayer("at session start", 3000)
        Native.nativeLog(TAG, "key capture service: " + ensureKeyCaptureService())
        startNetworkLog()

        if (drivesEnabled) startStorage() else Native.nativeLog(TAG, "folder redirection disabled by intent")
    }

    /**
     * Which H.264 decoders the box has and what they claim about themselves - once per process, and
     * only for an H.264 profile. On the test box every frame spends ~47 ms in the decoder although
     * low latency is asked for (6m); whether the decoder even knows the request is the first thing
     * to find out. Done before FreeRDP starts so that the probe's decoders are released before it
     * asks for its own: a box may allow only a few hardware decoders at a time.
     */
    private fun probeDecoders(): List<String> {
        if (decodersProbed) return emptyList()
        decodersProbed = true
        val lines = ArrayList<String>()
        val infos = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        } catch (e: Exception) {
            return listOf("decoder list unavailable: ${e.javaClass.simpleName}: ${e.message}")
        }
        for (info in infos) {
            if (info.isEncoder || info.supportedTypes.none { it.equals(MIME_AVC, ignoreCase = true) }) continue
            val line = StringBuilder("decoder ${info.name}")
            val paramLines = ArrayList<String>()
            try {
                val caps = info.getCapabilitiesForType(MIME_AVC)
                if (Build.VERSION.SDK_INT >= 29) line.append(" hw=${info.isHardwareAccelerated}")
                if (Build.VERSION.SDK_INT >= 30) {
                    line.append(" lowLatency=${caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)}")
                }
                if (Build.VERSION.SDK_INT >= 31 && info.isHardwareAccelerated) {
                    val codec = MediaCodec.createByCodecName(info.name)
                    try {
                        // One parameter per entry with its type, a few per line: the log cuts a
                        // line at 1024 characters, which is where 0.29 lost the end of the list.
                        val params = codec.supportedVendorParameters.map { name ->
                            val type = try {
                                when (codec.getParameterDescriptor(name)?.type) {
                                    MediaFormat.TYPE_INTEGER -> "int"
                                    MediaFormat.TYPE_LONG -> "long"
                                    MediaFormat.TYPE_FLOAT -> "float"
                                    MediaFormat.TYPE_STRING -> "string"
                                    MediaFormat.TYPE_BYTE_BUFFER -> "bytes"
                                    else -> "?"
                                }
                            } catch (e: Exception) {
                                "?"
                            }
                            "$name:$type"
                        }
                        line.append(" vendorParams=${params.size}")
                        params.chunked(4).forEach { paramLines += "decoder ${info.name} params: " + it.joinToString(" ") }
                    } finally {
                        codec.release()
                    }
                }
            } catch (e: Exception) {
                line.append(" (${e.javaClass.simpleName}: ${e.message})")
            }
            lines += line.toString()
            lines += paramLines
        }
        return lines
    }

    /**
     * A throughput line every few seconds, next to the RdpPerf lines. Together they separate "the
     * network cannot deliver it" from "the box cannot decode it", which is the open question about
     * how smooth movement is.
     */
    private fun startNetworkLog() {
        stopNetworkLog()
        Net.log("interfaces: " + Net.interfaces())
        val m = Net.Meter()
        meter = m
        val tick = object : Runnable {
            override fun run() {
                if (handle == 0L) return
                m.sample()?.let { Net.log(it) }
                handler.postDelayed(this, NET_SAMPLE_MS)
            }
        }
        meterTick = tick
        handler.postDelayed(tick, NET_SAMPLE_MS)
    }

    private fun stopNetworkLog() {
        meterTick?.let { handler.removeCallbacks(it) }
        meterTick = null
        meter = null
    }

    // ------------------------------------------------------------------ USB sticks

    /**
     * Reports what the box gives us, redirects whatever is already plugged in, and keeps watching
     * so that a stick plugged in mid-session shows up without reconnecting.
     */
    private fun startStorage() {
        val granted = Storage.hasAllFilesAccess()
        Native.nativeLog(TAG, if (granted) {
            "all files access: granted"
        } else {
            "all files access: MISSING - reading may work, writing will not. Grant it once with: " +
                    "adb shell appops set $packageName MANAGE_EXTERNAL_STORAGE allow"
        })
        Native.nativeLog(TAG, Storage.mountMode())
        Thread { Native.nativeLog(TAG, Storage.selfTestInternal()) }.start()

        syncDrives("session start")

        if (storageWatcher == null) {
            storageWatcher = StorageWatcher(this) { reason ->
                runOnUiThread { syncDrives(reason) }
            }.also { it.start() }
        }
    }

    /** Compares what is mounted with what the server has, and announces the difference. */
    private fun syncDrives(reason: String) {
        if (handle == 0L) return

        val mounted = Storage.mountedRemovable(this).associateBy { it.path }

        for (path in redirected.keys.toList()) {
            if (mounted.containsKey(path)) continue
            Native.nativeLog(TAG, "storage change ($reason): $path is gone")
            Native.nativeRemoveDrive(handle, path)
            redirected.remove(path)
        }

        for ((path, volume) in mounted) {
            if (redirected.containsKey(path)) continue
            Native.nativeLog(TAG, "storage change ($reason): ${volume.label} mounted at $path")
            if (Native.nativeAddDrive(handle, volume.label, path)) redirected[path] = volume
            // writing a megabyte to a slow stick must not block the UI thread
            Thread { Native.nativeLog(TAG, Storage.selfTest(volume)) }.start()
        }
    }

    /**
     * Android switches an accessibility service off when its app is force-stopped (and on some
     * builds when it is updated). With WRITE_SECURE_SETTINGS granted once over adb the app repairs
     * that itself, otherwise it can only report the state.
     */
    private fun ensureKeyCaptureService(): String {
        val component = "$packageName/${KeyCaptureService::class.java.name}"
        val short = "$packageName/.KeyCaptureService"

        // The free flavour does not declare the service (Play's accessibility policy, TASARIM.md 9).
        // The class is still compiled in, so ask the package manager instead of the class loader.
        val declared = packageManager.queryIntentServices(
            Intent("android.accessibilityservice.AccessibilityService").setPackage(packageName), 0
        ).any { it.serviceInfo?.name == KeyCaptureService::class.java.name }
        if (!declared) return "not part of this edition (Win key, Alt+Tab, F keys stay with Android)"
        val current = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        val enabled = current.split(':').any { it == component || it == short }
        if (enabled) return "enabled"

        if (checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) {
            return "NOT enabled and no WRITE_SECURE_SETTINGS grant (Win key, Alt+Tab, F keys stay with Android)"
        }

        return try {
            val updated = if (current.isBlank()) component else "$current:$component"
            Settings.Secure.putString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated)
            Settings.Secure.putInt(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            "was off, switched on by the app"
        } catch (e: SecurityException) {
            "NOT enabled, switching on failed: ${e.message}"
        }
    }

    /**
     * Ends the native session and calls [then] once it is really gone.
     *
     * nativeStop joins the FreeRDP thread, which can take up to ten seconds, so it does not belong
     * on the main thread: an ANR on a slow disconnect, and an outright deadlock while a certificate
     * question is open, because that thread is waiting for an answer from this one.
     *
     * Everything the old session still has to say arrives before the join returns and
     * [ignoreCallbacks] swallows it, so [then] starts from a clean slate.
     */
    private fun stopSession(then: (() -> Unit)? = null) {
        // "Disconnect" from the bar, a keyboard change: the desktop is still on the surface
        takeThumbnail()
        stopThumbnails()
        val h = handle
        handle = 0L
        redirected.clear()
        KeyForwarder.handle = 0L
        desktopWidth = 0
        desktopHeight = 0
        stopNetworkLog()

        if (h == 0L) {
            then?.invoke()
            return
        }

        ignoreCallbacks = true
        CertificateGate.abandon()
        Thread({
            Native.nativeSetSurface(h, null)
            Native.nativeStop(h)
            runOnUiThread {
                ignoreCallbacks = false
                then?.invoke()
            }
        }, "rdp-stop").start()
    }

    // ------------------------------------------------------------------ certificate

    /**
     * The one question this client has to ask, and the reason the session thread can block.
     *
     * A dialog rather than a view, because it has to be unmissable and because nothing else may be
     * touched while it is open. Keeping the answer is FreeRDP's job: [CertificateGate.TRUST] writes
     * the fingerprint to its known_hosts file under the app's private directory, and that server
     * never asks again unless its certificate changes.
     */
    private fun askAboutCertificate(request: CertificateGate.Request, answer: (Int) -> Unit) {
        if (isFinishing || isDestroyed) {
            answer(CertificateGate.REFUSE)
            return
        }

        val where = if (request.port == 3389) request.host else "${request.host}:${request.port}"
        val body = StringBuilder()
        body.append(
            getString(if (request.changed) R.string.cert_changed_body else R.string.cert_body, where)
        )
        body.append("\n\n").append(
            getString(
                R.string.cert_issuer,
                request.commonName.ifBlank { where },
                request.issuer.ifBlank { "?" }
            )
        )
        body.append("\n\n").append(getString(R.string.cert_fingerprint, request.fingerprint))
        if (request.changed) {
            body.append("\n\n")
                .append(getString(R.string.cert_old_fingerprint, request.oldFingerprint.orEmpty()))
        }

        var answered = false
        val settle = { value: Int ->
            if (!answered) {
                answered = true
                if (value == CertificateGate.REFUSE) certificateRefused = true
                answer(value)
            }
        }

        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(if (request.changed) R.string.cert_changed_title else R.string.cert_title)
            .setMessage(body.toString())
            .setCancelable(true)
            .setPositiveButton(R.string.cert_trust) { _, _ -> settle(CertificateGate.TRUST) }
            .setNeutralButton(R.string.cert_once) { _, _ -> settle(CertificateGate.ONCE) }
            .setNegativeButton(R.string.cert_refuse) { _, _ -> settle(CertificateGate.REFUSE) }
            // dismissed any other way - Back, the screen going away - counts as "no"
            .setOnDismissListener { settle(CertificateGate.REFUSE) }
            .show()
    }

    // ------------------------------------------------------------------ session bar

    override fun profile(): Profile? = ProfileStore.byId(this, profileId)

    override fun onCtrlAltDel() {
        KeyForwarder.sendCtrlAltDel()
    }

    /** Windows is told the layout when the session starts, so a new one means connecting again. */
    override fun onKeyboardLayout(layoutId: String) {
        val profile = profile() ?: return
        if (profile.keyboard.equals(layoutId, ignoreCase = true)) return
        profile.keyboard = layoutId
        ProfileStore.put(this, profile)
        sessionIntent = intentFor(this, profile, autoStarted)
        attempt = 0
        Native.nativeLog(TAG, "keyboard layout changed to $layoutId, reconnecting")
        stopSession { sessionIntent?.let { connect(it) } }
    }

    override fun onSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    override fun onDisconnect() {
        endSession()
    }

    // ------------------------------------------------------------------ surface

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (handle != 0L) Native.nativeSetSurface(handle, holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        Log.i(TAG, "surface ${width}x$height, view ${surfaceView.width}x${surfaceView.height}")
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (handle != 0L) Native.nativeSetSurface(handle, null)
    }

    // ------------------------------------------------------------------ native callbacks (FreeRDP thread)

    /** UI thread. The icon is set on every level so that no view under the pointer falls back to the arrow. */
    private fun setSystemPointer(icon: PointerIcon?) {
        window.decorView.pointerIcon = icon
        surfaceView.pointerIcon = icon
        // the layer is always right under the mouse, so it is the view Android asks first
        cursorLayer.pointerIcon = icon
    }

    /** UI thread, "layer" and "system" cursor modes. null hides the cursor. */
    private fun applyPointer(pointer: RemotePointer?) {
        if (pointer != null) currentPointer = pointer
        if (cursorMode == CURSOR_LAYER) {
            if (pointer == null) {
                cursorLayer.hide()
            } else {
                cursorLayer.setShape(pointer.bitmap, pointer.hotX, pointer.hotY)
                cursorLayer.show()
            }
            if (cursorEventsLogged < CURSOR_LOG_LIMIT) {
                cursorEventsLogged++
                logCursorLayer(if (pointer == null) "hide #$cursorEventsLogged" else "show #$cursorEventsLogged", 200)
            }
            return
        }
        setSystemPointer(pointer?.icon ?: nullIcon)
    }

    override fun onPointerSet(id: Long, pixels: IntArray, width: Int, height: Int, hotX: Int, hotY: Int) {
        if (width <= 0 || height <= 0) return
        val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        val pointer = RemotePointer(bitmap, hotX.coerceIn(0, width - 1), hotY.coerceIn(0, height - 1))
        if (cursorShapesLogged < CURSOR_LOG_LIMIT) {
            cursorShapesLogged++
            val opaque = pixels.count { it ushr 24 == 0xFF }
            val clear = pixels.count { it ushr 24 == 0 }
            Native.nativeLog(
                TAG, "cursor shape #$cursorShapesLogged: id $id, ${width}x$height, hot $hotX,$hotY, " +
                    "pixels opaque $opaque / see-through $clear / partial ${pixels.size - opaque - clear}"
            )
        }
        synchronized(pointers) { pointers[id] = pointer }
        runOnUiThread { applyPointer(pointer) }
    }

    /** UI thread. After [delayMs], so that a layout pass has been through. */
    private fun logCursorLayer(what: String, delayMs: Long) {
        cursorLayer.postDelayed({
            Native.nativeLog(TAG, "cursor layer $what: ${cursorLayer.describe()}, surface ${surfaceView.width}x${surfaceView.height}")
        }, delayMs)
    }

    override fun onPointerSelect(id: Long): Boolean {
        val pointer = synchronized(pointers) { pointers[id] } ?: return false
        runOnUiThread { applyPointer(pointer) }
        return true
    }

    override fun onPointerFree(id: Long) {
        synchronized(pointers) { pointers.remove(id) }
    }

    override fun onPointerHidden() {
        // in "native" mode this arrives once, when the client starts drawing the cursor itself;
        // in "layer" and "system" mode it is Windows hiding the cursor
        runOnUiThread { applyPointer(null) }
    }

    override fun onPointerDefault() {
        // Windows practically always sends a bitmap; keep whatever was shown last
        runOnUiThread { currentPointer?.let { applyPointer(it) } }
    }

    // ------------------------------------------------------------------ keyboard

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val sessionBar = bar

        // With no keyboard there is no right Ctrl + right Shift, so the remote's MENU key is the
        // way to the bar. Windows has no use for this key, so nothing is lost by keeping it here.
        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_UP) sessionBar?.toggle()
            return true
        }

        // The remote control's BACK closes the bar first and ends the session only when there is no
        // bar to close. A keyboard's Esc has scan code 1 and goes to Windows.
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.scanCode != SCAN_ESC) {
            if (KeyForwarder.logKeys) KeyForwarder.forward(event, "app")
            if (event.action == KeyEvent.ACTION_UP) {
                if (sessionBar?.isVisible == true) sessionBar.hide() else endSession()
            }
            return true
        }
        if (KeyForwarder.forward(event, "app")) return true
        return super.dispatchKeyEvent(event)
    }

    // ------------------------------------------------------------------ mouse

    private fun toDesktopX(x: Float): Int {
        val w = surfaceView.width
        if (w <= 0 || desktopWidth <= 0) return x.roundToInt()
        return (x * desktopWidth / w).roundToInt().coerceIn(0, desktopWidth - 1)
    }

    private fun toDesktopY(y: Float): Int {
        val h = surfaceView.height
        if (h <= 0 || desktopHeight <= 0) return y.roundToInt()
        return (y * desktopHeight / h).roundToInt().coerceIn(0, desktopHeight - 1)
    }

    private fun buttonFlag(button: Int): Int = when (button) {
        MotionEvent.BUTTON_PRIMARY -> PTR_FLAGS_BUTTON1
        MotionEvent.BUTTON_SECONDARY -> PTR_FLAGS_BUTTON2
        MotionEvent.BUTTON_TERTIARY -> PTR_FLAGS_BUTTON3
        else -> 0
    }

    /** True while something of ours is on screen and the pointer belongs to it, not to Windows. */
    private fun ownScreenShowing(): Boolean = bar?.isVisible == true || status?.isVisible == true

    /**
     * The surface covers the whole window and is focusable so that it can receive keys during a
     * session. While the bar or the reconnect panel is up that works against us: the surface either
     * keeps the focus or wins it back, and the remote never reaches the buttons - which is what
     * happened in 0.21. Taking its focusability away for that time leaves the overlay as the only
     * thing on screen that can be focused, so there is nothing for the D-pad to get lost in.
     */
    private fun releaseSurfaceFocus() {
        surfaceView.isFocusable = false
        surfaceView.isFocusableInTouchMode = false
    }

    private fun takeSurfaceFocus() {
        surfaceView.isFocusable = true
        surfaceView.isFocusableInTouchMode = true
        if (!ownScreenShowing()) surfaceView.requestFocus()
    }

    private fun handlePointer(event: MotionEvent): Boolean {
        if (handle == 0L) return false
        val x = toDesktopX(event.x)
        val y = toDesktopY(event.y)
        // before anything goes to the server: the point of the layer is not to wait for it
        if (cursorMode == CURSOR_LAYER) {
            cursorLayer.moveTo(
                event.x.coerceIn(0f, surfaceView.width.toFloat()),
                event.y.coerceIn(0f, surfaceView.height.toFloat())
            )
            if (!cursorMoveLogged) {
                cursorMoveLogged = true
                logCursorLayer("first mouse event at ${event.x.toInt()},${event.y.toInt()}", 200)
            }
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_MOVE ->
                Native.nativeMouse(handle, PTR_FLAGS_MOVE, x, y)

            MotionEvent.ACTION_BUTTON_PRESS -> {
                val flag = buttonFlag(event.actionButton)
                if (flag != 0) Native.nativeMouse(handle, flag or PTR_FLAGS_DOWN, x, y)
            }

            MotionEvent.ACTION_BUTTON_RELEASE -> {
                val flag = buttonFlag(event.actionButton)
                if (flag != 0) Native.nativeMouse(handle, flag, x, y)
            }

            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP -> {
                // mouse buttons are reported through ACTION_BUTTON_*; a touch screen gets a left click
                if (!event.isFromSource(InputDevice.SOURCE_MOUSE)) {
                    val down = event.actionMasked == MotionEvent.ACTION_DOWN
                    Native.nativeMouse(handle, PTR_FLAGS_BUTTON1 or (if (down) PTR_FLAGS_DOWN else 0), x, y)
                } else {
                    Native.nativeMouse(handle, PTR_FLAGS_MOVE, x, y)
                }
            }

            MotionEvent.ACTION_SCROLL -> {
                sendWheel(event.getAxisValue(MotionEvent.AXIS_VSCROLL), PTR_FLAGS_WHEEL, x, y)
                sendWheel(event.getAxisValue(MotionEvent.AXIS_HSCROLL), PTR_FLAGS_HWHEEL, x, y)
            }
        }
        return true
    }

    private fun sendWheel(amount: Float, axisFlag: Int, x: Int, y: Int) {
        if (amount == 0f) return
        val steps = (amount * 120).roundToInt().coerceIn(-255, 255)
        val flags = if (steps < 0) {
            axisFlag or PTR_FLAGS_WHEEL_NEGATIVE or ((-steps).inv() + 1 and WHEEL_ROTATION_MASK)
        } else {
            axisFlag or (steps and WHEEL_ROTATION_MASK)
        }
        Native.nativeMouse(handle, flags, x, y)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (!ownScreenShowing() && event.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) {
            return handlePointer(event)
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (ownScreenShowing()) return super.dispatchTouchEvent(event)
        return handlePointer(event)
    }

    companion object {
        const val TAG = "BoxToRDP"
        private const val MIME_AVC = "video/avc"
        private const val CURSOR_LAYER = "layer"
        private const val CURSOR_NATIVE = "native"
        private const val CURSOR_SYSTEM = "system"
        private const val CURSOR_LOG_LIMIT = 6
        private var decodersProbed = false

        const val EXTRA_PROFILE_ID = "profileId"

        /** The id of a quick connection (MainActivity): never stored, no tile, no picture. */
        const val QUICK_PROFILE_ID = "quick"

        private const val THUMBNAIL_FIRST_MS = 5_000L
        private const val THUMBNAIL_EVERY_MS = 60_000L
        const val EXTRA_AUTO = "auto"

        /** How many times a connection a person just asked for is retried before saying so. */
        private const val MANUAL_ATTEMPTS = 3
        private const val NET_SAMPLE_MS = 5_000L
        private const val FIRST_RETRY_MS = 2_000L
        private const val MAX_RETRY_MS = 15_000L

        /**
         * Turns a saved profile into the same intent extras the adb test loop uses, so there is
         * exactly one way into a session and DENEME.md keeps working unchanged.
         *
         * [auto] marks a session the box started by itself: it keeps trying to reach a server that
         * is not answering yet, instead of giving up and showing a message nobody is there to read.
         */
        /**
         * [stored] as saved; the linked user, if any, is filled in here ([ProfileStore.resolved]).
         * [user]/[domain]/[password], when given, are what was just typed into CredentialPrompt
         * and win over what is stored - they may not have been saved.
         */
        fun intentFor(
            context: android.content.Context,
            stored: Profile,
            auto: Boolean = false,
            user: String? = null,
            domain: String? = null,
            password: String? = null,
        ): Intent {
            val profile = ProfileStore.resolved(context, stored).let { p ->
                if (password == null) p else p.copy().also {
                    it.user = user ?: p.user
                    it.domain = domain ?: p.domain
                    it.password = password
                }
            }
            return Intent(context, SessionActivity::class.java).apply {
                putExtra(EXTRA_PROFILE_ID, profile.id)
                if (auto) putExtra(EXTRA_AUTO, true)
                putExtra("host", profile.host)
                if (profile.port != 3389) putExtra("port", profile.port)
                if (profile.user.isNotBlank()) putExtra("user", profile.user)
                if (profile.password.isNotEmpty()) putExtra("pass", profile.password)
                if (profile.domain.isNotBlank()) putExtra("domain", profile.domain)
                if (profile.width > 0) putExtra("w", profile.width)
                if (profile.height > 0) putExtra("h", profile.height)
                putExtra("gfx", profile.gfx)
                if (profile.scale != 100) putExtra("scale", profile.scale)
                if (profile.cursorScale != 100) putExtra("cursorScale", profile.cursorScale)
                putExtra("kbd", profile.keyboard)
                putExtra("sound", profile.sound)
                putExtra("anim", profile.menuAnimations)
                putExtra("drag", profile.windowDrag)
                putExtra("drives", if (profile.drives) "auto" else "off")
            }
        }
        const val SCAN_ESC = 1

        const val PTR_FLAGS_HWHEEL = 0x0400
        const val PTR_FLAGS_WHEEL = 0x0200
        const val PTR_FLAGS_WHEEL_NEGATIVE = 0x0100
        const val PTR_FLAGS_MOVE = 0x0800
        const val PTR_FLAGS_DOWN = 0x8000
        const val PTR_FLAGS_BUTTON1 = 0x1000
        const val PTR_FLAGS_BUTTON2 = 0x2000
        const val PTR_FLAGS_BUTTON3 = 0x4000
        const val WHEEL_ROTATION_MASK = 0x01FF
    }
}
