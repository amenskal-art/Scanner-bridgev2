package com.scannerbridge.bridge.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.scannerbridge.bridge.CrashApp
import com.scannerbridge.bridge.R
import com.scannerbridge.bridge.databinding.ActivityMainBinding
import com.scannerbridge.bridge.server.FrameBridge
import com.scannerbridge.bridge.server.MjpegServer
import com.scannerbridge.bridge.server.StreamForegroundService
import com.scannerbridge.bridge.util.NetworkUtils
import com.scannerbridge.bridge.util.PairingClient
import kotlin.concurrent.thread

/**
 * Flow (PC shows the QR, this phone's webcam reads it):
 *  1. Plug in the USB-C webcam -> live feed shows.
 *  2. Tap "Scan PC Code". The webcam frames are scanned for the PC's QR.
 *  3. On decode: parse {pc_ip, port, token}, start the MJPEG server, then POST
 *     this phone's own stream address back to the PC gate.
 *  4. PC auto-connects to this phone's stream.
 */
class MainActivity : AppCompatActivity(),
    CameraBridgeFragment.Callbacks, MjpegServer.Listener {

    private lateinit var binding: ActivityMainBinding

    private val streamPort = 8080
    private var server: MjpegServer? = null
    private var frameBridge: FrameBridge? = null
    private var cameraFragment: CameraBridgeFragment? = null

    private var cameraReady = false
    // Most recent negotiated frame size, used to size the fullscreen preview
    // so the video fills the screen (center-crop) instead of letterboxing.
    @Volatile private var lastFrameW = 16
    @Volatile private var lastFrameH = 9
    private var streaming = false
    private var scanning = false
    private var pairedPcName = ""

    private val ui = Handler(Looper.getMainLooper())

    private val permReq = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) { attachCameraFragment() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // We drive orientation ourselves (portrait normally, landscape only in
        // fullscreen). The activity handles config changes itself (manifest
        // configChanges) so rotation never recreates it / tears the camera down.
        requestedOrientation =
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT

        binding.actionButton.setOnClickListener { toggleScanning() }
        binding.stopButton.setOnClickListener { stopEverything() }
        setupCameraControls()
        setupFullscreen()

        // If we crashed last time, show the reason on screen instead of
        // disappearing silently.
        val lastCrash = CrashApp.readAndClear(application)
        if (lastCrash != null) {
            showCrashDialog(lastCrash)
        }

        requestRuntimePermissions()
        startStatsTicker()
        updateUi()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // Rotation handled in-place. Re-apply preview geometry after the new
        // dimensions settle, so fullscreen stays edge-to-edge and portrait
        // stays glued to the slot.
        binding.rootContainer.post {
            if (isFullscreen) applyFullscreenPreviewSizing() else positionPreviewOverSlot()
        }
    }

    private fun showCrashDialog(text: String) {
        try {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Previous crash details")
                .setMessage(text.take(4000))
                .setPositiveButton("Copy") { _, _ ->
                    val cb = getSystemService(Context.CLIPBOARD_SERVICE)
                            as android.content.ClipboardManager
                    cb.setPrimaryClip(
                        android.content.ClipData.newPlainText("crash", text))
                    toast("Crash log copied")
                }
                .setNegativeButton("Dismiss", null)
                .show()
        } catch (_: Throwable) {}
    }

    // ---------------- permissions ----------------
    private fun requestRuntimePermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED) needed += Manifest.permission.CAMERA
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) needed += Manifest.permission.POST_NOTIFICATIONS
        if (needed.isNotEmpty()) permReq.launch(needed.toTypedArray())
        else attachCameraFragment()
    }

    private fun attachCameraFragment() {
        if (cameraFragment != null) return
        // Post to the main looper so we never commit a fragment transaction
        // during the permission-result callback window (which throws on
        // Android 14+). Also guard the whole thing so an AUSBC init failure
        // shows a message instead of silently killing the app.
        ui.post {
            if (cameraFragment != null) return@post
            if (isFinishing || isDestroyed) return@post
            try {
                val frag = CameraBridgeFragment.newInstance().apply {
                    callbacks = this@MainActivity
                }
                cameraFragment = frag
                supportFragmentManager.beginTransaction()
                    .replace(binding.previewHost.id, frag)
                    .commitAllowingStateLoss()
            } catch (t: Throwable) {
                cameraFragment = null
                binding.scanHint.text =
                    "Scanner engine failed to start: ${t.message ?: t.javaClass.simpleName}"
                toast("Scanner init failed (see message)")
            }
        }
    }

    // ---------------- scan control ----------------
    // Launches the phone-camera QR scanner and handles its result.
    private val qrScanLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val text = result.data?.getStringExtra(QrScanActivity.EXTRA_QR)
            if (!text.isNullOrBlank()) handleScannedQr(text)
        }
    }

    private fun toggleScanning() {
        if (streaming) { toast("Already paired and streaming"); return }
        // Scan the PC's QR with the PHONE camera (not the webcam). The webcam
        // does not need to be connected yet — it's only used for streaming
        // after pairing.
        qrScanLauncher.launch(android.content.Intent(this, QrScanActivity::class.java))
    }

    /** Called with the text decoded by the phone-camera scanner. */
    private fun handleScannedQr(text: String) {
        val target = PairingClient.parsePcQr(text) ?: run {
            toast("That QR isn't a Scanner Pro pairing code.")
            return
        }
        binding.scanHint.text = "Code read \u2014 connecting to PC ${target.ip}..."
        updateUi()
        pairWithPc(target)
    }

    private fun pairWithPc(target: PairingClient.PcTarget) {
        val phoneIp = NetworkUtils.getLocalIpAddress()
        if (phoneIp == null) {
            runOnUiThread { toast("No Wi-Fi. Join the same network as the PC.") }
            return
        }

        // Start the local MJPEG server first so it's live when the PC connects.
        startStreaming(phoneIp)

        // Then call the PC gate back with our address (off the UI thread).
        thread {
            val name = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
            val ok = PairingClient.sendAddress(
                target = target,
                phoneIp = phoneIp,
                streamPort = streamPort,
                deviceName = name
            )
            runOnUiThread {
                if (ok) {
                    pairedPcName = target.ip
                    binding.scanHint.text = "Paired. The PC is now receiving your scanner."
                    toast("Paired with PC")
                } else {
                    binding.scanHint.text =
                        "Couldn't reach the PC gate at ${target.ip}:${target.port}. " +
                        "Same Wi-Fi? Try again."
                    toast("Pairing callback failed")
                }
                updateUi()
            }
        }
    }

    // ---------------- streaming ----------------
    private fun startStreaming(phoneIp: String) {
        if (streaming) return
        val srv = MjpegServer(streamPort).apply { listener = this@MainActivity }
        val bridge = FrameBridge(srv)
        server = srv
        frameBridge = bridge
        cameraFragment?.frameBridge = bridge
        srv.start()
        streaming = true

        val url = NetworkUtils.buildStreamUrl(phoneIp, streamPort)
        // On Android 14+ starting a FGS can throw if the app isn't in a valid
        // state. The stream works without it; the service only keeps things
        // alive with the screen off. So never let it crash the app.
        try {
            val svc = Intent(this, StreamForegroundService::class.java)
                .putExtra(StreamForegroundService.EXTRA_URL, url)
            ContextCompat.startForegroundService(this, svc)
        } catch (t: Throwable) {
            // streaming still works in the foreground; just log to the UI
            runOnUiThread { binding.scanHint.text =
                "Streaming (note: background keep-alive unavailable on this OS)." }
        }

        runOnUiThread {
            updateUi()
        }
    }

    private fun stopEverything() {
        scanning = false
        cameraFragment?.frameBridge = null
        server?.stop()
        server = null
        frameBridge = null
        streaming = false
        pairedPcName = ""
        stopService(Intent(this, StreamForegroundService::class.java))
        binding.scanHint.text = "Tap Scan PC Code, then aim the scanner at the QR on your PC."
        updateUi()
        toast("Stopped")
    }

    // ---------------- UI ----------------
    private fun updateUi() {
        binding.actionButton.text = when {
            streaming -> "Paired \u2713"
            scanning -> "Scanning... (tap to stop)"
            else -> "Scan PC Code"
        }
        binding.actionButton.isEnabled = !streaming
        binding.stopButton.visibility = if (streaming || scanning) View.VISIBLE else View.GONE

        val online = streaming
        binding.statusDot.setBackgroundResource(
            if (online) R.drawable.dot_online else R.drawable.dot_offline)
        binding.statusText.text = when {
            streaming -> "Streaming"
            scanning -> "Scanning"
            cameraReady -> "Scanner ready"
            else -> "No scanner"
        }
    }

    private fun startStatsTicker() {
        ui.postDelayed(object : Runnable {
            override fun run() {
                val fps = frameBridge?.fpsCounter?.fps ?: 0
                binding.fpsBadge.text = "$fps fps"
                binding.statFps.text = fps.toString()
                binding.statClients.text = (server?.connectedClients ?: 0).toString()
                frameBridge?.let { fb ->
                    if (cameraReady && fb.frameWidth > 0)
                        binding.statRes.text = "${fb.frameWidth}\u00d7${fb.frameHeight}"
                }
                ui.postDelayed(this, 1000)
            }
        }, 1000)
    }

    // ---------------- scanner controls ----------------
    // Guards re-entrancy: when we programmatically move a SeekBar to reflect a
    // PC-pushed value, we must NOT echo it back into the shared state.
    @Volatile private var applyingRemote = false

    private fun setupCameraControls() {
        // Collapse/expand
        binding.controlsHeader.setOnClickListener {
            val body = binding.controlsBody
            val showing = body.visibility == View.VISIBLE
            body.visibility = if (showing) View.GONE else View.VISIBLE
            binding.controlsToggle.text = if (showing) "Show" else "Hide"
        }

        // A user-driven slider change does two things: drive the camera AND
        // write into the shared control state (source="ui") so the PC sees it.
        fun seek(sb: android.widget.SeekBar, name: String, apply: (Int) -> Unit) {
            sb.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: android.widget.SeekBar?, value: Int, fromUser: Boolean) {
                    if (!fromUser || applyingRemote) return
                    apply(value)
                    server?.controlState?.applyOne(name, value, "ui")
                }
                override fun onStartTrackingTouch(s: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(s: android.widget.SeekBar?) {}
            })
        }

        seek(binding.sbBrightness, "brightness") { cameraFragment?.ctlSetBrightness(it) }
        seek(binding.sbExposure,   "exposure")   { cameraFragment?.ctlSetExposure(it) }
        seek(binding.sbContrast,   "contrast")   { cameraFragment?.ctlSetContrast(it) }
        seek(binding.sbSaturation, "saturation") { cameraFragment?.ctlSetSaturation(it) }
        seek(binding.sbGain,       "gain")       { cameraFragment?.ctlSetGain(it) }
        seek(binding.sbSharpness,  "sharpness")  { cameraFragment?.ctlSetSharpness(it) }
        seek(binding.sbZoom,       "zoom")       { cameraFragment?.ctlSetZoom(it) }
        seek(binding.sbWbTemp,     "wb_temp")    { cameraFragment?.ctlSetWbTemp(it) }

        binding.cbAutoWb.setOnCheckedChangeListener { _, on ->
            if (applyingRemote) return@setOnCheckedChangeListener
            cameraFragment?.ctlSetAutoWhiteBalance(on)
            server?.controlState?.applyOne("auto_wb", if (on) 100 else 0, "ui")
        }
    }

    /** Apply one control (by shared-state name) to the live camera. */
    private fun applyControlToCamera(name: String, value: Int) {
        val frag = cameraFragment ?: return
        when (name) {
            "brightness" -> frag.ctlSetBrightness(value)
            "exposure"   -> frag.ctlSetExposure(value)
            "contrast"   -> frag.ctlSetContrast(value)
            "saturation" -> frag.ctlSetSaturation(value)
            "gain"       -> frag.ctlSetGain(value)
            "sharpness"  -> frag.ctlSetSharpness(value)
            "zoom"       -> frag.ctlSetZoom(value)
            "wb_temp"    -> frag.ctlSetWbTemp(value)
            "auto_wb"    -> frag.ctlSetAutoWhiteBalance(value >= 50)
        }
    }

    /**
     * Called by the server (off the main thread) when the PC changed controls.
     * Apply them to the camera and move the matching SeekBars so the phone UI
     * reflects the PC in real time.
     */
    override fun onControlsChanged(changed: List<String>, source: String) {
        val cs = server?.controlState ?: return
        runOnUiThread {
            applyingRemote = true
            try {
                for (name in changed) {
                    val v = when (name) {
                        "brightness" -> cs.brightness
                        "exposure"   -> cs.exposure
                        "contrast"   -> cs.contrast
                        "saturation" -> cs.saturation
                        "gain"       -> cs.gain
                        "sharpness"  -> cs.sharpness
                        "zoom"       -> cs.zoom
                        "wb_temp"    -> cs.wbTemp
                        "auto_wb"    -> if (cs.autoWb) 100 else 0
                        else -> continue
                    }
                    applyControlToCamera(name, v)
                    // Reflect in the UI without re-triggering the listener.
                    when (name) {
                        "brightness" -> binding.sbBrightness.progress = v
                        "exposure"   -> binding.sbExposure.progress = v
                        "contrast"   -> binding.sbContrast.progress = v
                        "saturation" -> binding.sbSaturation.progress = v
                        "gain"       -> binding.sbGain.progress = v
                        "sharpness"  -> binding.sbSharpness.progress = v
                        "zoom"       -> binding.sbZoom.progress = v
                        "wb_temp"    -> binding.sbWbTemp.progress = v
                        "auto_wb"    -> binding.cbAutoWb.isChecked = (v >= 50)
                    }
                }
            } finally {
                applyingRemote = false
            }
        }
    }

    /**
     * Push the current UI slider/checkbox values to the camera AND seed the
     * shared control state. UVC control setters only take effect once the
     * camera is open, so the initial slider positions are dead until applied
     * here (called from onCameraOpened).
     */
    private fun applyInitialCameraControls() {
        val frag = cameraFragment ?: return
        try {
            frag.ctlSetAutoWhiteBalance(binding.cbAutoWb.isChecked)
            frag.ctlSetBrightness(binding.sbBrightness.progress)
            frag.ctlSetExposure(binding.sbExposure.progress)
            frag.ctlSetContrast(binding.sbContrast.progress)
            frag.ctlSetSaturation(binding.sbSaturation.progress)
            frag.ctlSetGain(binding.sbGain.progress)
            frag.ctlSetSharpness(binding.sbSharpness.progress)
            frag.ctlSetZoom(binding.sbZoom.progress)
            // Seed shared state so the PC starts in sync (source="ui").
            server?.controlState?.let { cs ->
                cs.applyOne("brightness", binding.sbBrightness.progress, "ui")
                cs.applyOne("exposure", binding.sbExposure.progress, "ui")
                cs.applyOne("contrast", binding.sbContrast.progress, "ui")
                cs.applyOne("saturation", binding.sbSaturation.progress, "ui")
                cs.applyOne("gain", binding.sbGain.progress, "ui")
                cs.applyOne("sharpness", binding.sbSharpness.progress, "ui")
                cs.applyOne("zoom", binding.sbZoom.progress, "ui")
                cs.applyOne("wb_temp", binding.sbWbTemp.progress, "ui")
                cs.applyOne("auto_wb", if (binding.cbAutoWb.isChecked) 100 else 0, "ui")
            }
        } catch (_: Throwable) { }
    }

    // ---------------- fullscreen / landscape ----------------
    private var isFullscreen = false
    // Remembers where the controls card normally lives so we can put it back.
    private var controlsCardParent: ViewGroup? = null
    private var controlsCardIndex: Int = -1
    // Layout listener that keeps previewHost positioned over previewSlot in
    // portrait. Installed once.
    private var previewPositioner: android.view.ViewTreeObserver.OnGlobalLayoutListener? = null

    private fun setupFullscreen() {
        binding.fullscreenButton.setOnClickListener { enterFullscreen() }
        binding.fsExitButton.setOnClickListener { exitFullscreen() }
        binding.fsToggleControlsButton.setOnClickListener { toggleFullscreenControls() }

        // Keep the permanent camera host glued over the in-card slot whenever
        // we're NOT in fullscreen. Runs on every layout pass (covers scrolling,
        // rotation, control panel expand/collapse, etc.).
        previewPositioner = android.view.ViewTreeObserver.OnGlobalLayoutListener {
            if (!isFullscreen) positionPreviewOverSlot()
        }
        binding.rootContainer.viewTreeObserver.addOnGlobalLayoutListener(previewPositioner)
        binding.rootContainer.post { if (!isFullscreen) positionPreviewOverSlot() }
    }

    /** Position/size previewHost to exactly overlap previewSlot (portrait). */
    private fun positionPreviewOverSlot() {
        val slot = binding.previewSlot
        val host = binding.previewHost
        if (slot.width == 0 || slot.height == 0) return

        val rootLoc = IntArray(2)
        val slotLoc = IntArray(2)
        binding.rootContainer.getLocationInWindow(rootLoc)
        slot.getLocationInWindow(slotLoc)
        val x = (slotLoc[0] - rootLoc[0]).toFloat()
        val y = (slotLoc[1] - rootLoc[1]).toFloat()

        val lp = host.layoutParams as FrameLayout.LayoutParams
        if (lp.width != slot.width || lp.height != slot.height) {
            lp.width = slot.width
            lp.height = slot.height
            host.layoutParams = lp
        }
        host.translationX = x
        host.translationY = y

        // Hide the floating preview if the slot has scrolled (mostly) out of
        // the visible content area, so it doesn't hover over the header/other
        // cards. Compare against the scroll viewport height.
        val viewportH = binding.contentScroll.height
        val mostlyVisible = (y + slot.height * 0.4f) > 0f &&
                            (y + slot.height * 0.6f) < viewportH
        host.visibility = if (mostlyVisible) View.VISIBLE else View.INVISIBLE
    }

    private fun enterFullscreen() {
        if (isFullscreen) return
        isFullscreen = true

        // Landscape + immersive (hide status/nav bars), like YouTube.
        requestedOrientation =
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        hideSystemBars(true)

        // Hide the scrollable content; show the on-video controls overlay.
        binding.contentScroll.visibility = View.GONE
        binding.fullscreenOverlay.visibility = View.VISIBLE

        // The camera host is NOT re-parented — we just resize it to fill the
        // screen and clear the slot translation. No SurfaceTexture teardown =>
        // no freeze. Sizing for center-crop happens in applyFullscreenPreviewSizing().
        binding.previewHost.translationX = 0f
        binding.previewHost.translationY = 0f
        binding.rootContainer.post { applyFullscreenPreviewSizing() }

        // Move the (surface-less) scanner-controls card into the floating
        // overlay panel so it can be shown/hidden over the video.
        val card = binding.controlsCard
        controlsCardParent = card.parent as? ViewGroup
        controlsCardIndex = controlsCardParent?.indexOfChild(card) ?: -1
        controlsCardParent?.removeView(card)
        binding.fsControlsHost.addView(card)
        binding.controlsBody.visibility = View.VISIBLE
        binding.controlsHeader.visibility = View.GONE
        binding.fsControlsScroll.visibility = View.GONE
        binding.fsToggleControlsButton.text = "Controls"
    }

    /**
     * Size previewHost to fill the screen with CENTER-CROP, so the live feed
     * has no black bars in landscape (YouTube-style). We make the host taller/
     * wider than the screen as needed so the AUSBC view (which letterboxes to
     * the true camera aspect inside the host) ends up covering the whole screen;
     * the root FrameLayout clips the overflow.
     */
    private fun applyFullscreenPreviewSizing() {
        if (!isFullscreen) return
        val host = binding.previewHost
        val screenW = binding.rootContainer.width
        val screenH = binding.rootContainer.height
        if (screenW == 0 || screenH == 0) return

        val videoAspect = lastFrameW.toFloat() / lastFrameH.toFloat()   // e.g. 16:9
        val screenAspect = screenW.toFloat() / screenH.toFloat()

        val w: Int
        val h: Int
        if (screenAspect > videoAspect) {
            // Screen wider than video: match width, overflow height (crop top/bottom).
            w = screenW
            h = (screenW / videoAspect).toInt()
        } else {
            // Screen taller/narrower: match height, overflow width (crop sides).
            h = screenH
            w = (screenH * videoAspect).toInt()
        }
        val lp = host.layoutParams as FrameLayout.LayoutParams
        lp.width = w
        lp.height = h
        host.layoutParams = lp
        // Center the overscanned host so the crop is symmetric.
        host.translationX = ((screenW - w) / 2f)
        host.translationY = ((screenH - h) / 2f)
        host.visibility = View.VISIBLE
    }

    private fun exitFullscreen() {
        if (!isFullscreen) return
        isFullscreen = false

        requestedOrientation =
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        hideSystemBars(false)

        binding.fullscreenOverlay.visibility = View.GONE
        binding.contentScroll.visibility = View.VISIBLE

        // Put the controls card back where it was (cheap; no surface).
        val card = binding.controlsCard
        (card.parent as? ViewGroup)?.removeView(card)
        binding.controlsHeader.visibility = View.VISIBLE
        binding.controlsBody.visibility = View.GONE
        binding.controlsToggle.text = "Show"
        controlsCardParent?.let { parent ->
            val idx = controlsCardIndex.coerceIn(0, parent.childCount)
            parent.addView(card, idx)
        }
        binding.fsControlsScroll.visibility = View.GONE

        // Re-glue the camera host over the in-card slot once layout settles.
        binding.rootContainer.post { positionPreviewOverSlot() }
    }

    private fun toggleFullscreenControls() {
        val panel = binding.fsControlsScroll
        val showing = panel.visibility == View.VISIBLE
        panel.visibility = if (showing) View.GONE else View.VISIBLE
        binding.fsToggleControlsButton.text = if (showing) "Controls" else "Hide"
    }

    private fun hideSystemBars(hide: Boolean) {
        val controller = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        if (hide) {
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
            controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, true)
            controller.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onBackPressed() {
        if (isFullscreen) {
            exitFullscreen()
            return
        }
        super.onBackPressed()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ---------------- camera callbacks ----------------
    override fun onCameraOpened(width: Int, height: Int) {
        cameraReady = true
        if (width > 0 && height > 0) {
            lastFrameW = width
            lastFrameH = height
        }
        // If we're already streaming (paired before the webcam opened), make
        // sure this freshly-opened camera feeds the live bridge so real frames
        // replace the placeholder on the PC.
        if (frameBridge != null) {
            cameraFragment?.frameBridge = frameBridge
        }
        // UVC control setters only work once the camera is open. Push the
        // current slider values now so brightness etc. actually take effect.
        applyInitialCameraControls()
        runOnUiThread {
            binding.previewPlaceholder.visibility = View.GONE
            binding.statRes.text = "${width}\u00d7${height}"
            // If we're in fullscreen, re-apply the crop sizing now that we know
            // the true frame aspect ratio.
            if (isFullscreen) applyFullscreenPreviewSizing()
            updateUi()
        }
    }

    override fun onCameraClosed() {
        cameraReady = false
        runOnUiThread {
            binding.previewPlaceholder.visibility = View.VISIBLE
            binding.statRes.text = "--"
            updateUi()
        }
    }

    // ---------------- server callbacks ----------------
    override fun onClientCountChanged(count: Int) {
        runOnUiThread { binding.statClients.text = count.toString() }
    }

    override fun onServerError(message: String) {
        runOnUiThread { toast("Server error: $message") }
    }

    override fun onDestroy() {
        if (streaming || scanning) stopEverything()
        super.onDestroy()
    }
}
