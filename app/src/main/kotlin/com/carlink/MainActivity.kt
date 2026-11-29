package com.carlink

import android.Manifest
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.carlink.cluster.ClusterBindingState
import com.carlink.logging.FileLogManager
import com.carlink.logging.LogPreset
import com.carlink.logging.Logger
import com.carlink.logging.LoggingPreferences
import com.carlink.logging.apply
import com.carlink.logging.logWarn
import com.carlink.logging.logInfo
import com.carlink.logging.logWarn
import com.carlink.media.MediaSessionManager
import com.carlink.util.LogCallback
import com.carlink.util.WindowMetricsCompat
import com.carlink.navigation.NavigationStateManager
import com.carlink.protocol.AdapterConfig
import com.carlink.protocol.KnownDevices
import com.carlink.ui.MainScreen
import com.carlink.ui.SettingsScreen
import com.carlink.ui.components.captureSurfaceBitmap
import com.carlink.ui.components.rememberVideoSurfaceState
import com.carlink.util.DebugProps
import com.carlink.ui.settings.AdapterConfigPreference
import com.carlink.ui.settings.DisplayMode
import com.carlink.ui.settings.DisplayModePreference
import com.carlink.ui.theme.CarlinkTheme
import com.carlink.util.IconAssets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Main Activity — Entry Point for Carlink Native.
 *
 * The sole Activity in the app; owns every long-lived session object.
 *
 * Responsibilities:
 *  - Boot sequencing (logging → cluster component toggle → display mode → deferred
 *    CarlinkManager init) on the main thread.
 *  - Ownership of [CarlinkManager] and [FileLogManager] (nullable to survive being
 *    destroyed before init completes).
 *  - Runtime permission chain (mic → location; Android system dialogs are sequential,
 *    so the mic callback triggers the location request rather than firing in parallel).
 *  - Display-mode policy: four [DisplayMode] branches control system-bar visibility,
 *    cutout clipping, and SafeArea metadata. See [applyDisplayMode] + [initializeCarlinkManager].
 *  - In-place session reinit on display-mode change via [reinitializeForDisplayMode]
 *    (tier-2 restart; replaces the historical Process.killProcess approach).
 *  - USB attach (onNewIntent, via manifest intent-filter) + detach (BroadcastReceiver)
 *    handling for faster disconnect detection than USB-transfer error paths provide.
 *  - Cluster binding lifecycle: [launchCarAppActivity] starts the Templates Host →
 *    cluster chain, [restartClusterBinding] tears it down and re-establishes.
 *  - Compose UI host: the top-level [CarlinkApp] composable keeps [MainScreen]
 *    continuously composed (to preserve the VideoSurface / HWC plane) underneath the
 *    dashboard ([SettingsScreen]), which is the base UI and is removed only while a
 *    session is STREAMING so the video shows through.
 *
 * Single LAUNCHER activity owning USB/video/audio/surface wiring; function count is that surface.
 */
@Suppress("TooManyFunctions")
class MainActivity : ComponentActivity() {
    // Nullable to prevent UninitializedPropertyAccessException if Activity
    // is destroyed before initialization completes (e.g., low memory kill)
    private var carlinkManager: CarlinkManager? = null
    private var fileLogManager: FileLogManager? = null

    /**
     * App-scope MediaSession reference. Owned and lifecycle-managed by
     * [CarlinkMediaBrowserService] — this Activity only reads the live singleton via
     * [MediaSessionManager.instance] / [MediaSessionManager.getOrCreate] to pass into
     * [CarlinkManager]. Never released from here; the MBS releases on its own
     * `onDestroy`. Survival across tier-2 CarlinkManager rebuilds is now a property of
     * the Service lifecycle (Service stays alive across Activity destruction), not a
     * property of this field.
     *
     * Boot-race fix (2026-05-03): previously this Activity created the manager, which
     * meant the session didn't exist until the user tapped the launcher icon — AAOS
     * auto-launches the MBS at boot and probes onGetSession within ~50ms, so the
     * Activity-scoped initialize never won the race. Ownership moved to MBS.onCreate.
     */
    private var mediaSessionManager: MediaSessionManager? = null

    /**
     * LogCallback routed to the app's [com.carlink.logging.Logger] + any active file log.
     * Passed to [MediaSessionManager] so its lifecycle events surface through the same
     * infrastructure that [CarlinkManager] uses. Stable singleton — one instance per
     * Activity lifetime, safe to share across rebuilds.
     */
    private val mediaSessionLogCallback =
        object : LogCallback {
            override fun log(message: String) {
                logInfo(message, tag = "MEDIA_SESSION")
            }

            override fun log(tag: String, message: String) {
                logInfo(message, tag = tag)
            }
        }
    // Main-thread-only invariant: written in reinitializeForDisplayMode() and read from
    // initializeCarlinkManager()/onResume(). Both sides dispatch on the main thread
    // (decorView.post, postDelayed, lifecycle callbacks), so no @Volatile needed.
    private var currentDisplayMode: DisplayMode = DisplayMode.SYSTEM_UI_VISIBLE

    // Observable state for Compose — replacement triggers recomposition of CarlinkApp
    private val carlinkManagerState = mutableStateOf<CarlinkManager?>(null)
    private val displayModeState = mutableStateOf(DisplayMode.SYSTEM_UI_VISIBLE)

    // Pending reinit handler — tracked for cancellation on rapid display mode changes
    private var pendingReinitRunnable: Runnable? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    // Main-thread only. Bumped by every initializeCarlinkManager() pass and by every teardown
    // (reinitializeForDisplayMode, onDestroy). The decoder probe completes asynchronously; its
    // result builds a CarlinkManager only if the generation is unchanged since it was started.
    private var managerInitGeneration = 0

    // Permission launchers — chained: mic callback triggers location request
    private val locationPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { isGranted ->
            logInfo("Location permission ${if (isGranted) "granted" else "denied"}", tag = "MAIN")
        }

    // Android permission dialogs are sequential, not overlappable — launching both
    // in parallel would drop the second. The mic callback triggers location, and
    // both denials are survivable: CarlinkManager still constructs; mic features
    // (Siri, AA voice, phone call capture) fail silently, and GPS forwarding
    // (AdapterConfig.gpsForwarding) is a no-op without ACCESS_FINE_LOCATION.
    private val micPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { isGranted ->
            logInfo("Microphone permission ${if (isGranted) "granted" else "denied"}", tag = "MAIN")
            // Chain: request location after mic dialog completes
            requestLocationPermission()
        }

    /**
     * BroadcastReceiver for USB attach and detach.
     *
     * Detach: immediate detection of physical removal (faster than waiting for transfer
     * errors). Attach: lets a re-plug short-circuit the reconnect backoff. Both filter to
     * known Carlinkit VID/PID pairs; other USB devices are ignored.
     */
    private val usbHotplugReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                val device =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    } ?: return
                if (!KnownDevices.isKnownDevice(device.vendorId, device.productId)) return

                when (intent.action) {
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        logWarn(
                            "[USB_DETACH] Carlinkit device detached: VID=0x${device.vendorId.toString(16)} " +
                                "PID=0x${device.productId.toString(16)} path=${device.deviceName}",
                            tag = "MAIN",
                        )
                        carlinkManager?.onUsbDeviceDetached()
                    }

                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                        logInfo(
                            "[USB_ATTACH] Carlinkit device attached: VID=0x${device.vendorId.toString(16)} " +
                                "PID=0x${device.productId.toString(16)} path=${device.deviceName}",
                            tag = "MAIN",
                        )
                        carlinkManager?.onUsbDeviceAttached()
                    }
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Enable edge-to-edge display
        enableEdgeToEdge()

        // Keep screen on during projection
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Initialize logging
        initializeLogging()

        // Apply cluster service component state before Templates Host discovers it
        AdapterConfigPreference.getInstance(this).applyClusterComponentState(this)

        // Load display mode preference and apply BEFORE calculating display dimensions
        // This ensures correct viewport sizing - fullscreen immersive uses full screen (1920x1080),
        // other modes use usable area excluding visible system bars
        loadAndApplyDisplayMode()

        // Defer CarlinkManager creation to the next main-looper tick so the decorView is
        // attached before initializeCarlinkManager() reads insets. WindowMetricsCompat
        // .stableWindowInsets requires an attached decorView; otherwise it returns CONSUMED
        // (all-zero) insets and the resolution mis-computes.
        // NOTE: currentWindowMetrics.bounds is the FULL display (2400x960) regardless of
        // decorFitsSystemWindows — verified via dumpsys (mBounds/mAppBounds = 2400x960 in
        // SYSTEM_UI_VISIBLE). The 788 usable height comes from subtracting the system-bar
        // insets exactly ONCE in initializeCarlinkManager()'s when-branch, not from a clipped
        // bounds. (Prior comment claimed bounds reflected a post-clip 2400x788 rect — false;
        // that would double-count with the inset subtraction and yield 616.)
        // Compose renders `if (manager != null)` while we wait, so the UI boots on the black
        // root surface and the dashboard appears as soon as the manager is ready. The manager
        // itself is created asynchronously, after DecoderCompat's off-main-thread probe answers.
        window.decorView.post {
            if (!isDestroyed && !isFinishing) {
                initializeCarlinkManager()
            }
        }

        // Request permissions if needed (location is chained after mic dialog)
        requestMicrophonePermission()

        // Register USB attach/detach receiver for immediate hotplug detection
        registerUsbHotplugReceiver()

        // Launch CarAppActivity to trigger Templates Host → cluster binding chain.
        // Skipped entirely when cluster navigation is disabled — no reason to start
        // the CarAppActivity → RendererService → CarlinkClusterService chain.
        if (AdapterConfigPreference.getInstance(this).getClusterNavigationSync()) {
            // Delayed to avoid interrupting USB permission dialog on first connect.
            Handler(Looper.getMainLooper()).postDelayed({
                if (!isDestroyed && !isFinishing) {
                    launchCarAppActivity()
                }
            }, 4000)
        }

        // Set up Compose UI
        // CarlinkManager is observed via mutableStateOf — replacement during display mode
        // reinit triggers full recomposition without Activity restart.
        setContent {
            val manager = carlinkManagerState.value
            val displayMode = displayModeState.value
            CarlinkTheme {
                // Explicit black: don't fall back to MaterialTheme.colorScheme.surface here.
                // CarlinkTheme is permanently dark now (see Theme.kt), but this root layer stays
                // pinned to a literal color rather than the theme's surface token, so it can't
                // regress to a light paint here even if the theme's resolution logic changes
                // again later — this was the exact leak site history (now-removed LightColorScheme
                // bled through here when isSystemInDarkTheme() read false on this hardware).
                Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
                    if (manager != null) {
                        CarlinkApp(
                            carlinkManager = manager,
                            fileLogManager = fileLogManager,
                            displayMode = displayMode,
                            onResetCluster = ::restartClusterBinding,
                            onReinitForDisplayMode = ::reinitializeForDisplayMode,
                            // Reset Box (dashboard) rebuilds the full manager via the same
                            // path display-mode changes use. Turns a probabilistic repair
                            // into a deterministic one: new SurfaceView, fresh HWC plane,
                            // fresh WindowMetrics, renegotiated Open() — every time.
                            onResetConnection = { reinitializeForDisplayMode(currentDisplayMode) },
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Restore display mode when returning to app
        // System may have shown bars while app was in background
        applyDisplayMode(currentDisplayMode)
    }

    override fun onStart() {
        super.onStart()
        // Resume video decoding when app returns to foreground
        // On AAOS, Surface may remain valid while app is in background, but
        // BufferQueue can stall. Resume codec and request keyframe for immediate video.
        logInfo("[LIFECYCLE] onStart - resuming video", tag = "MAIN")
        carlinkManager?.resumeVideo()
    }

    override fun onStop() {
        super.onStop()
        // Pause video decoding when app goes to background
        // On AAOS, when another app covers this app (Maps, Phone, etc.), the Surface
        // may remain valid but SurfaceFlinger stops consuming frames. This causes
        // BufferQueue to fill up, stalling the decoder. Flushing prevents this.
        // USB connection and audio continue unaffected.
        logInfo("[LIFECYCLE] onStop - pausing video", tag = "MAIN")
        carlinkManager?.pauseVideo()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Only re-launch cluster binding for actual USB re-attach events.
        // The "bring back" REORDER_TO_FRONT intent from launchCarAppActivity()
        // also arrives here (singleTop) — must NOT re-trigger the launch cycle.
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            // Only launch cluster binding if cluster navigation is enabled
            if (AdapterConfigPreference.getInstance(this).getClusterNavigationSync()) {
                logInfo("[LIFECYCLE] onNewIntent: USB_DEVICE_ATTACHED — re-launching cluster binding", tag = "MAIN")
                launchCarAppActivity()
            }

            // Auto-connect when adapter re-enumerates (e.g., after reboot or replug).
            // Routed through onUsbDeviceAttached so a duplicate attach (runtime receiver +
            // this intent) cannot start two connections.
            carlinkManager?.onUsbDeviceAttached()
        }
    }

    override fun onDestroy() {
        super.onDestroy()

        // Drop any decoder-probe result still in flight (isDestroyed also guards it).
        managerInitGeneration++

        // Unregister USB attach/detach receiver
        unregisterUsbHotplugReceiver()

        // Release the CarlinkManager (it detaches its transport callback from the
        // MediaSession but does NOT release it — see CarlinkManager.release KDoc).
        // The MediaSession itself is owned by CarlinkMediaBrowserService; it releases
        // on its own onDestroy. Just drop the local reference here.
        carlinkManager?.release()
        mediaSessionManager = null
        fileLogManager?.release()

        logInfo("MainActivity destroyed", tag = "MAIN")
    }

    private fun initializeLogging() {
        // Initialize file logging
        val packageInfo = packageManager.getPackageInfo(packageName, 0)
        val appVersion = "${packageInfo.versionName}+${packageInfo.longVersionCode}"

        fileLogManager =
            FileLogManager(
                context = this,
                sessionPrefix = "carlink",
                appVersion = appVersion,
            )

        // Configure debug-only logging based on build type
        // In release builds, verbose pipeline logging is disabled for performance
        // Users can re-enable via Pipeline Debug preset in settings
        val isDebugBuild = BuildConfig.DEBUG
        Logger.setDebugLoggingEnabled(isDebugBuild)

        // Apply default log preset based on build type
        // Release: SILENT (errors only) - user can override via settings
        // Debug: NORMAL (standard logging)
        if (!isDebugBuild) {
            LogPreset.SILENT.apply()
        }

        // Auto-restore user's log preset and file logging from previous session.
        // Must restore preset BEFORE enabling file logging — otherwise SILENT
        // filters everything and the log file stays header-only.
        CoroutineScope(Dispatchers.IO).launch {
            val prefs = LoggingPreferences.getInstance(this@MainActivity)
            val preset = prefs.logLevelFlow.first()
            preset.apply()
            val enabled = prefs.loggingEnabledFlow.first()
            if (enabled) {
                fileLogManager?.enable()
            }
        }

        logInfo("Carlink Native starting - version $appVersion", tag = "MAIN")
        logInfo("[LOGGING] Debug logging: ${if (isDebugBuild) "ENABLED" else "DISABLED (release build)"}", tag = "MAIN")
    }

    // CarlinkManager bring-up + callback wiring; one ordered setup path, refactoring risks startup.
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun initializeCarlinkManager() {
        // Get window metrics to determine USABLE area (excluding system UI).
        // WindowMetricsCompat falls back to Display.getRealMetrics + WindowInsetsCompat
        // on API 29 (AAOS 10); the API 30+ path is unchanged.
        val bounds = WindowMetricsCompat.displayBounds(windowManager)
        val windowInsets = WindowMetricsCompat.stableWindowInsets(windowManager, window.decorView)

        // Separate inset sources for per-mode SafeArea computation
        val systemBarInsets =
            windowInsets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())
        val cutoutInsets =
            windowInsets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.displayCutout())
        val chromeInsets =
            windowInsets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )

        // Compute video resolution and SafeArea insets per display mode
        val videoWidth: Int
        val videoHeight: Int
        val safeInsetTop: Int
        val safeInsetBottom: Int
        val safeInsetLeft: Int
        val safeInsetRight: Int

        when (currentDisplayMode) {
            DisplayMode.SYSTEM_UI_VISIBLE -> {
                // System bars + cutouts both reduce video area; use the union (not the sum) of the two
                // inset types, since on hardware where the cutout sits inside the status bar's footprint,
                // summing them double-counts the same chrome region. No SafeArea needed.
                videoWidth = bounds.width() - chromeInsets.left - chromeInsets.right
                videoHeight = bounds.height() - chromeInsets.top - chromeInsets.bottom
                safeInsetTop = 0
                safeInsetBottom = 0
                safeInsetLeft = 0
                safeInsetRight = 0
            }

            DisplayMode.STATUS_BAR_HIDDEN -> {
                // Nav bar visible (subtract from video), status bar hidden (cutout exposed top/sides)
                videoWidth = bounds.width() - systemBarInsets.left - systemBarInsets.right
                videoHeight = bounds.height() - systemBarInsets.bottom
                safeInsetTop = cutoutInsets.top
                safeInsetBottom = 0 // nav bar covers bottom
                safeInsetLeft = cutoutInsets.left
                safeInsetRight = cutoutInsets.right
            }

            DisplayMode.NAV_BAR_HIDDEN -> {
                // Status bar visible (subtract from video), nav bar hidden (cutout exposed bottom/sides)
                videoWidth = bounds.width()
                videoHeight = bounds.height() - systemBarInsets.top
                // Video starts below the status bar; only the part of the top cutout that extends
                // past it is exposed. Status bar does not always cover the cutout (ct5_base: T:115, bar 0).
                safeInsetTop = maxOf(0, cutoutInsets.top - systemBarInsets.top)
                safeInsetBottom = cutoutInsets.bottom
                safeInsetLeft = cutoutInsets.left
                safeInsetRight = cutoutInsets.right
            }

            DisplayMode.FULLSCREEN_IMMERSIVE -> {
                // Full screen, all cutout areas exposed
                videoWidth = bounds.width()
                videoHeight = bounds.height()
                safeInsetTop = cutoutInsets.top
                safeInsetBottom = cutoutInsets.bottom
                safeInsetLeft = cutoutInsets.left
                safeInsetRight = cutoutInsets.right
            }
        }

        // Get DPI from display metrics
        val displayMetrics = resources.displayMetrics
        val dpi = displayMetrics.densityDpi

        // Round to even numbers for H.264 compatibility
        val evenWidth = videoWidth and 1.inv()
        val evenHeight = videoHeight and 1.inv()

        // Load icons from assets for adapter initialization
        val (icon120, icon180, icon256) = IconAssets.loadIcons(this)
        val iconsLoaded = icon120 != null && icon180 != null && icon256 != null

        // Load bundled aa_gps_fix.sh — pushed to adapter /tmp on every init (full + minimal).
        // Inline single-asset load; no dedicated util warranted for one file.
        val gpsFixScriptBytes =
            try {
                this.assets.open("aa_gps_fix.sh").use { it.readBytes() }
            } catch (e: java.io.IOException) {
                logWarn("[GPS_FIX] Failed to load aa_gps_fix.sh asset: ${e.message}")
                null
            }

        // Load bundled patched ARMiPhoneIAP2 — pushed to adapter /tmp/bin on every init to
        // preempt phone_link_deamon's first-spawn factory copy. 233 KiB, single SendFile.
        val patchedIap2BinaryBytes =
            try {
                this.assets.open("ARMiPhoneIAP2.patched").use { it.readBytes() }
            } catch (e: java.io.IOException) {
                logWarn("[IAP2_PATCH] Failed to load ARMiPhoneIAP2.patched asset: ${e.message}")
                null
            }

        // Platform-specific overrides. PlatformDetector.detect caches its MediaCodecList scan
        // and sample-rate read per process; CarlinkManager.initialize re-detects from cache.
        // gminfo37 (and the AAOS emulator for development parity): hide the CarPlay OEM
        // "Exit" icon — GM AAOS has its own back-nav; the OEM tile collides visually.
        // Other platforms keep the OEM icon visible (existing factory behavior). Wired into
        // /etc/airplay.conf via AdapterConfig.oemIconVisible which generateAirplayConfig now
        // honors.
        val platformInfo = com.carlink.platform.PlatformDetector.detect(this)
        val oemIconVisibleForPlatform = !platformInfo.requiresImmersiveDefaults()

        // Load user-configured adapter settings from sync cache (instant, no I/O blocking)
        // These are optional - only configured settings are sent to the adapter
        val userConfig = AdapterConfigPreference.getInstance(this).getUserConfigSync()

        // Apply video resolution preference (must be before ViewArea/SafeArea construction)
        // AUTO = use detected usable dimensions, otherwise use user-selected resolution
        val userSelectedResolution = !userConfig.videoResolution.isAuto
        val (requestedWidth, requestedHeight) =
            if (userConfig.videoResolution.isAuto) {
                Pair(evenWidth, evenHeight)
            } else {
                // User selected a specific resolution - use it for adapter config
                // Note: Surface size remains the actual display size for touch normalization
                Pair(userConfig.videoResolution.width, userConfig.videoResolution.height)
            }
        // Clamp to a size the local H.264 decoder can actually start. Identity on any device
        // whose decoder handles the requested size (gminfo37, emulator); see DecoderCompat for
        // the vendor-driver case where advertised capabilities exceed the real limit. Applies
        // to explicit picks too, since the picklist offers the raw display size.
        //
        // The probe runs on its own thread: it is a chain of synchronous, uninterruptible
        // binder calls into the codec HAL, and a slow or wedged decoder (cold ignition boot,
        // emulator without video hardware) blocked this main-thread tick long enough to miss
        // the window-focus ACK and ANR. The manager is built when the result is posted back;
        // Compose shows the loading overlay until then (carlinkManagerState stays null).
        // On timeout the requested size is used unchanged, the same as an inconclusive probe.
        //
        // completeInit captures this pass's metrics/config. It runs only if no newer
        // initialize/teardown happened meanwhile (generation check), so a late result can
        // never create a second manager or one built from stale display-mode metrics.
        val generation = ++managerInitGeneration

        fun completeInit(
            configWidth: Int,
            configHeight: Int,
        ) {
            val decoderClamped = configWidth != requestedWidth || configHeight != requestedHeight
            // Config intentionally differs from the surface when the user pinned a resolution OR
            // the decoder clamp shrank it. Both need inset scaling and both must suppress the
            // surface-vs-codec divergence WARN in CarlinkManager.
            val configPinned = userSelectedResolution || decoderClamped

            // Build binary ViewArea/SafeArea data using the configured resolution.
            // ViewArea/SafeArea must match OPEN message dimensions (safeArea ⊆ viewArea ⊆ display).
            val viewAreaData = buildViewAreaData(configWidth, configHeight)
            val safeAreaData =
                if (configPinned) {
                    // Scale cutout insets from display coordinates to custom resolution coordinates.
                    // Linear scaling assumes cutouts are rectangular window-edge margins (true on
                    // AAOS displays we've seen). Non-uniform X/Y scaling is OK here because cutout
                    // insets are axis-aligned.
                    val scaleX = configWidth.toFloat() / evenWidth.toFloat()
                    val scaleY = configHeight.toFloat() / evenHeight.toFloat()
                    buildSafeAreaData(
                        configWidth,
                        configHeight,
                        (safeInsetTop * scaleY).toInt(),
                        (safeInsetBottom * scaleY).toInt(),
                        (safeInsetLeft * scaleX).toInt(),
                        (safeInsetRight * scaleX).toInt(),
                    )
                } else {
                    buildSafeAreaData(configWidth, configHeight, safeInsetTop, safeInsetBottom, safeInsetLeft, safeInsetRight)
                }

            // Map user config enums to AdapterConfig values
            val micType =
                when (userConfig.micSource) {
                    com.carlink.ui.settings.MicSourceConfig.APP -> "os"
                    com.carlink.ui.settings.MicSourceConfig.PHONE -> "box"
                }
            val wifiType =
                when (userConfig.wifiBand) {
                    com.carlink.ui.settings.WiFiBandConfig.BAND_5GHZ -> "5ghz"
                    com.carlink.ui.settings.WiFiBandConfig.BAND_24GHZ -> "24ghz"
                }

            val config =
                AdapterConfig(
                    width = configWidth,
                    height = configHeight,
                    fps = userConfig.fps.fps,
                    dpi = dpi,
                    // Config deliberately != surface: user pick (non-AUTO) or decoder clamp
                    userSelectedResolution = configPinned,
                    icon120Data = icon120,
                    icon180Data = icon180,
                    icon256Data = icon256,
                    gpsFixScriptData = gpsFixScriptBytes,
                    patchedIap2BinaryData = patchedIap2BinaryBytes,
                    oemIconVisible = oemIconVisibleForPlatform,
                    // User-configured audio transfer mode (false=adapter, true=bluetooth)
                    audioTransferMode = userConfig.audioTransferMode,
                    // Hardcoded to 48kHz - professional quality audio for GM AAOS
                    sampleRate = 48000,
                    // User-configured mic, wifi, call quality, and media delay
                    micType = micType,
                    wifiType = wifiType,
                    callQuality = userConfig.callQuality.value,
                    mediaDelay = userConfig.mediaDelay.delayMs,
                    viewAreaData = viewAreaData,
                    safeAreaData = safeAreaData,
                    gpsForwarding = userConfig.gpsForwarding,
                )

            logInfo(
                "[WINDOW] Bounds: ${bounds.width()}x${bounds.height()}, " +
                    "Video: ${evenWidth}x$evenHeight, " +
                    "Cutout: T:${cutoutInsets.top} B:${cutoutInsets.bottom} " +
                    "L:${cutoutInsets.left} R:${cutoutInsets.right}, " +
                    "DisplayMode: ${currentDisplayMode.name}",
                tag = "MAIN",
            )
            logInfo(
                "Display config: ${config.width}x${config.height}@${config.fps}fps, ${config.dpi}dpi" +
                    (if (decoderClamped) " (decoder-clamped from ${requestedWidth}x$requestedHeight)" else ""),
                tag = "MAIN",
            )
            logInfo(
                "Icons loaded: $iconsLoaded " +
                    "(120: ${icon120?.size ?: 0}B, 180: ${icon180?.size ?: 0}B, " +
                    "256: ${icon256?.size ?: 0}B)",
                tag = "MAIN",
            )
            logInfo(
                "[ADAPTER_CONFIG] User config: " +
                    "audioTransferMode=${if (userConfig.audioTransferMode) "bluetooth" else "adapter"}, " +
                    "sampleRate=48000Hz (hardcoded), mic=$micType, wifi=$wifiType, " +
                    "callQuality=${userConfig.callQuality.name}, " +
                    "mediaDelay=${userConfig.mediaDelay.name}(${userConfig.mediaDelay.delayMs}ms), " +
                    "resolution=${userConfig.videoResolution.toStorageString()} (adapter: ${configWidth}x$configHeight)",
                tag = "MAIN",
            )

            applyAudioTransferModeToMediaSession(config.audioTransferMode)

            carlinkManager = CarlinkManager(this, config, mediaSessionManager)
            carlinkManagerState.value = carlinkManager
            displayModeState.value = currentDisplayMode
        }

        com.carlink.platform.DecoderCompat.adjustAsync(
            requestedWidth,
            requestedHeight,
            platformInfo.hardwareH264DecoderName,
            mainHandler,
        ) { (configWidth, configHeight) ->
            if (generation != managerInitGeneration || isDestroyed || isFinishing) {
                logInfo(
                    "[DECODER_PROBE] Discarding result for ${requestedWidth}x$requestedHeight " +
                        "(superseded by a newer init/teardown, or activity finishing)",
                    tag = "MAIN",
                )
                return@adjustAsync
            }
            completeInit(configWidth, configHeight)
        }
    }

    /**
     * Map the new config's `audioTransferMode` onto the app-scope [MediaSessionManager]
     * singleton (owned by [CarlinkMediaBrowserService]).
     *
     * - ADAPTER mode: take a reference to the singleton so [CarlinkManager] can publish
     *   metadata. The MBS already initialized it at boot; we never call `initialize()`
     *   from the Activity anymore.
     * - BLUETOOTH mode: drop our local reference and flip the session to placeholder
     *   via [MediaSessionManager.setInactive]. Crucially we do NOT call `release()` —
     *   destroying the session token here would re-trigger the boot-race-equivalent
     *   stale-card bug if the user toggles back to ADAPTER.
     *
     * Defensive bootstrap: if the singleton somehow isn't present yet (MBS not started
     * for any reason), we call [MediaSessionManager.getOrCreate] + `initialize()` to
     * cover the gap. In normal flow this branch is never taken.
     *
     * @param audioTransferMode `false` = ADAPTER (audio routed via USB, media session
     *   actively published), `true` = BLUETOOTH (audio via phone BT, session stays
     *   registered but inactive).
     *
     * Nesting is the null/state guards around the optional MediaSession reconfigure.
     */
    @Suppress("NestedBlockDepth")
    private fun applyAudioTransferModeToMediaSession(audioTransferMode: Boolean) {
        if (!audioTransferMode) {
            if (mediaSessionManager == null) {
                mediaSessionManager = MediaSessionManager.instance()
                    ?: try {
                        // Defensive — should not be reached in normal flow because MBS.onCreate
                        // already bootstrapped the singleton. Pass applicationContext for the
                        // same StaticFieldLeak-free lifetime guarantees as the MBS path.
                        MediaSessionManager.getOrCreate(applicationContext, mediaSessionLogCallback).apply {
                            initialize()
                        }.also {
                            logWarn(
                                "[MEDIA_SESSION] singleton missing — bootstrapped from Activity (unexpected)",
                                tag = "MAIN",
                            )
                        }
                    } catch (e: Exception) {
                        logWarn(
                            "[MEDIA_SESSION] bootstrap failed — running without AAOS media integration: ${e.message}",
                            tag = "MAIN",
                        )
                        null
                    }
                if (mediaSessionManager != null) {
                    logInfo("[MEDIA_SESSION] Singleton acquired (ADAPTER mode)", tag = "MAIN")
                }
            }
        } else {
            mediaSessionManager?.let {
                logInfo("[MEDIA_SESSION] Audio mode switched to BLUETOOTH — flipping session inactive", tag = "MAIN")
                it.setInactive()
            }
            mediaSessionManager = null
        }
    }

    /**
     * Reinitialize the adapter session for a new display mode WITHOUT killing the app.
     *
     * Replaces the old Process.killProcess() approach. Performs a Tier-2 session restart:
     * 1. Save new display mode preference
     * 2. Stop adapter session (graceful teardown)
     * 3. Release old CarlinkManager
     * 4. Apply new system bar visibility
     * 5. Recalculate resolution from fresh WindowMetrics
     * 6. Create new CarlinkManager with new AdapterConfig
     * 7. Compose recomposes via carlinkManagerState → new surface → initialize() → start()
     *
     * The adapter sees a clean disconnect + reconnect with correct new resolution.
     * End state is identical to kill+relaunch.
     */
    fun reinitializeForDisplayMode(newMode: DisplayMode) {
        // Cancel any pending reinit from a previous rapid display mode change
        pendingReinitRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingReinitRunnable = null

        val displayModeChanged = newMode != currentDisplayMode
        logInfo(
            "[DISPLAY_REINIT] Begin — switching from ${currentDisplayMode.name} to ${newMode.name}" +
                " (displayModeChanged=$displayModeChanged)",
            tag = "MAIN",
        )

        // When display mode changes, reset video resolution to Auto.
        // The old custom resolution was calculated for the old display bounds —
        // keeping it would cause stretch/shrink with the new bounds.
        // Write sync cache directly (not DataStore) to guarantee getUserConfigSync()
        // reads the updated value when initializeCarlinkManager() runs after 200ms.
        if (displayModeChanged) {
            val adapterConfigPref = AdapterConfigPreference.getInstance(this)
            val currentRes = adapterConfigPref.getUserConfigSync().videoResolution
            if (!currentRes.isAuto) {
                logInfo(
                    "[DISPLAY_REINIT] Resetting video resolution from ${currentRes.toStorageString()} to AUTO" +
                        " (display mode changed, old resolution invalid for new bounds)",
                    tag = "MAIN",
                )
                // Sync cache write is immediate — guarantees initializeCarlinkManager reads AUTO
                adapterConfigPref.setVideoResolutionSync(
                    com.carlink.ui.settings.VideoResolutionConfig.AUTO,
                )
            }
        }

        // 1. Tear down current adapter session.
        // Invalidate any decoder probe still in flight from an earlier initializeCarlinkManager()
        // pass: its result must not build a manager from the old mode's metrics during the
        // 200 ms settle window below (the rebuild pass then leaks it by overwriting the field).
        managerInitGeneration++
        val oldManager = carlinkManager
        if (oldManager != null) {
            logInfo("[DISPLAY_REINIT] Stopping current adapter session", tag = "MAIN")
            // Clear Compose reference FIRST — stops surface callbacks into old manager
            carlinkManagerState.value = null
            oldManager.release()
            carlinkManager = null
            logInfo("[DISPLAY_REINIT] Old CarlinkManager released", tag = "MAIN")
        }

        // 2. Apply new display mode (shows/hides system bars)
        currentDisplayMode = newMode
        applyDisplayMode(newMode)
        logInfo("[DISPLAY_REINIT] Applied display mode: ${newMode.name}", tag = "MAIN")

        // 3. Wait for system-bar animation + WindowMetrics to settle after bar visibility
        //    change, then rebuild CarlinkManager with fresh resolution. 200ms (not the
        //    more naive "one frame" = 16ms) covers the animated system-bar transition
        //    (typically 100–150ms on AAOS) plus the async WM attribute-change propagation
        //    triggered by `window.attributes = lp` in applyDisplayMode().
        val reinitRunnable = Runnable {
            if (!isDestroyed && !isFinishing) {
                logInfo("[DISPLAY_REINIT] Rebuilding CarlinkManager with new metrics", tag = "MAIN")
                initializeCarlinkManager()
                logInfo(
                    "[DISPLAY_REINIT] Rebuild dispatched — CarlinkManager is created once the decoder probe answers",
                    tag = "MAIN",
                )
            }
            pendingReinitRunnable = null
        }
        pendingReinitRunnable = reinitRunnable
        mainHandler.postDelayed(reinitRunnable, 200)
    }

    /** Build HU_VIEWAREA_INFO (24 bytes): [screen_w, screen_h, view_w, view_h, originX, originY] */
    private fun buildViewAreaData(
        width: Int,
        height: Int,
    ): ByteArray =
        ByteBuffer
            .allocate(24)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(width)
            .putInt(height) // screen dims
            .putInt(width)
            .putInt(height) // viewarea dims (same)
            .putInt(0)
            .putInt(0) // origin
            .array()

    /**
     * Build HU_SAFEAREA_INFO (20 bytes): [safe_w, safe_h, originX, originY, drawOutside]
     * Params are the individual safe-area dimensions written to the wire frame.
     */
    @Suppress("LongParameterList")
    private fun buildSafeAreaData(
        videoW: Int,
        videoH: Int,
        insetTop: Int,
        insetBottom: Int,
        insetLeft: Int,
        insetRight: Int,
    ): ByteArray {
        val safeW = videoW - insetLeft - insetRight
        val safeH = videoH - insetTop - insetBottom
        val hasInsets = (insetTop or insetBottom or insetLeft or insetRight) != 0
        return ByteBuffer
            .allocate(20)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(safeW)
            .putInt(safeH)
            .putInt(insetLeft)
            .putInt(insetTop)
            .putInt(if (hasInsets) 1 else 0) // wallpaper outside safe area only when cutouts exist
            .array()
    }

    private fun requestMicrophonePermission() {
        when {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED -> {
                logInfo("Microphone permission already granted", tag = "MAIN")
                // Already granted — chain to location request directly
                requestLocationPermission()
            }

            else -> {
                logInfo("Requesting microphone permission", tag = "MAIN")
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                // Location will be requested in mic launcher callback
            }
        }
    }

    private fun requestLocationPermission() {
        when {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED -> {
                logInfo("Location permission already granted", tag = "MAIN")
            }

            else -> {
                logInfo("Requesting location permission", tag = "MAIN")
                locationPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }
    }

    /**
     * Loads display mode preference and applies it.
     * Uses synchronous SharedPreferences cache to avoid ANR.
     *
     * No try/catch: a SharedPreferences read exception here would propagate through
     * onCreate and crash the Activity. Low probability (the file is tiny and local),
     * but a failure path exists. The read's default is `DisplayMode.SYSTEM_UI_VISIBLE`
     * (see DisplayModePreference.getDisplayModeSync), matching the field initializer.
     */
    private fun loadAndApplyDisplayMode() {
        // Read preference from sync cache (instant, no I/O blocking)
        // This ensures the viewport is correctly sized before the first build
        currentDisplayMode = DisplayModePreference.getInstance(this).getDisplayModeSync()
        displayModeState.value = currentDisplayMode

        applyDisplayMode(currentDisplayMode)
        logInfo("[DISPLAY_MODE] Applied mode: ${currentDisplayMode.name}", tag = "MAIN")
    }

    /**
     * Applies the specified display mode by showing/hiding system bars.
     *
     * @param mode The display mode to apply
     */
    private fun applyDisplayMode(mode: DisplayMode) {
        val windowInsetsController = WindowCompat.getInsetsController(window, window.decorView)
        val lp = window.attributes
        // LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS is API 30; SHORT_EDGES (API 28) is the
        // pre-30 equivalent. gminfo3.7 has no display cutout, so the two are identical
        // on the target hardware.
        val edgeToEdgeCutoutMode =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }

        when (mode) {
            DisplayMode.SYSTEM_UI_VISIBLE -> {
                // Edge-to-edge (window stays full-display); Compose windowInsetsPadding in
                // MainScreen subtracts the system bars exactly once. Using decorFits=true here
                // double-counts the bars on warm re-dispatch (788 -> 616). [FIX UNDER TEST]
                WindowCompat.setDecorFitsSystemWindows(window, false)
                lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                window.attributes = lp
                windowInsetsController.show(WindowInsetsCompat.Type.systemBars())
            }

            DisplayMode.STATUS_BAR_HIDDEN -> {
                // Edge-to-edge: video extends into hidden-bar + cutout regions.
                // SafeArea metadata tells the phone to keep clickable UI out of those zones.
                WindowCompat.setDecorFitsSystemWindows(window, false)
                lp.layoutInDisplayCutoutMode = edgeToEdgeCutoutMode
                window.attributes = lp
                windowInsetsController.hide(WindowInsetsCompat.Type.statusBars())
                windowInsetsController.show(WindowInsetsCompat.Type.navigationBars())
                windowInsetsController.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }

            DisplayMode.NAV_BAR_HIDDEN -> {
                WindowCompat.setDecorFitsSystemWindows(window, false)
                lp.layoutInDisplayCutoutMode = edgeToEdgeCutoutMode
                window.attributes = lp
                windowInsetsController.show(WindowInsetsCompat.Type.statusBars())
                windowInsetsController.hide(WindowInsetsCompat.Type.navigationBars())
                windowInsetsController.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }

            DisplayMode.FULLSCREEN_IMMERSIVE -> {
                WindowCompat.setDecorFitsSystemWindows(window, false)
                lp.layoutInDisplayCutoutMode = edgeToEdgeCutoutMode
                window.attributes = lp
                windowInsetsController.hide(WindowInsetsCompat.Type.systemBars())
                windowInsetsController.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
    }

    /**
     * Registers the USB attach/detach receiver (both actions, one filter).
     */
    private fun registerUsbHotplugReceiver() {
        val filter =
            IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbHotplugReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbHotplugReceiver, filter)
        }
        logInfo("[USB_HOTPLUG] Registered USB attach/detach receiver", tag = "MAIN")
    }

    /**
     * Launches CarAppActivity in a separate task to trigger Templates Host binding.
     * Combined with taskAffinity="zeno.carlink.templates" and singleTask launch mode,
     * this opens in its own task stack without disturbing MainActivity.
     *
     * Guarded by [ClusterBindingState.sessionAlive] — only launches if no live session
     * exists. The cluster session can be torn down by the Templates Host / Car App Host
     * around USB re-enumeration (the specific "RendererServiceBinder.terminate()"
     * mechanism previously cited in comments is not present in this repo — treat the
     * teardown as black-box Host behavior). Must therefore be callable from both
     * onCreate() and onNewIntent().
     *
     * Post-launch, re-elevates MainActivity with FLAG_ACTIVITY_REORDER_TO_FRONT after
     * 1s. That 1s is the upper-bound pinned by [ClusterMainSession.RelayScreen]'s KDoc
     * ("visible for ~1s before MainActivity returns to front") — change here and the
     * RelayScreen duration changes too.
     */
    private fun launchCarAppActivity() {
        if (ClusterBindingState.sessionAlive) {
            logInfo("[CLUSTER] Cluster session still alive — will retry after teardown", tag = "MAIN")
            Handler(Looper.getMainLooper()).postDelayed({
                if (!isDestroyed && !isFinishing && !ClusterBindingState.sessionAlive) {
                    logInfo("[CLUSTER] Old session torn down — retrying launch", tag = "MAIN")
                    launchCarAppActivity()
                }
            }, 4000)
            return
        }

        try {
            val intent =
                Intent().apply {
                    setClassName(this@MainActivity, "androidx.car.app.activity.CarAppActivity")
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION
                }
            startActivity(intent)
            logInfo("[CLUSTER] Launched CarAppActivity for Templates Host binding", tag = "MAIN")

            // Bring MainActivity back quickly — binding is IPC-based and doesn't
            // need CarAppActivity in the foreground. 1s is enough for the handshake.
            Handler(Looper.getMainLooper()).postDelayed({
                if (!isDestroyed && !isFinishing) {
                    val bringBack =
                        Intent(this@MainActivity, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_NO_ANIMATION
                        }
                    startActivity(bringBack)
                    logInfo("[CLUSTER] Brought MainActivity back to foreground", tag = "MAIN")
                }
            }, 1000)
        } catch (e: Exception) {
            logWarn("[CLUSTER] Failed to launch CarAppActivity: ${e.message}", tag = "MAIN")
        }
    }

    /**
     * Tears down the cluster binding chain and re-establishes it.
     * Clears nav state → kills CarAppActivity task → waits for teardown → relaunches.
     *
     * [ActivityManager.getAppTasks] returns only the calling package's tasks, so the
     * CarAppActivity match is guaranteed to be ours. `singleTask` on the manifest
     * declaration guarantees at most one matching task — the `break` after first match
     * is intentional.
     */
    fun restartClusterBinding() {
        logWarn("[CLUSTER] restartClusterBinding() — tearing down and re-establishing binding chain", tag = "MAIN")
        NavigationStateManager.clear()
        val am = getSystemService(ActivityManager::class.java)
        for (appTask in am.appTasks) {
            if (appTask.taskInfo?.baseActivity?.className == "androidx.car.app.activity.CarAppActivity") {
                logInfo("[CLUSTER] Finishing CarAppActivity task (taskId=${appTask.taskInfo?.taskId})", tag = "MAIN")
                appTask.finishAndRemoveTask()
                break
            }
        }
        Handler(Looper.getMainLooper()).postDelayed({
            if (!isDestroyed && !isFinishing) {
                logInfo("[CLUSTER] Re-launching CarAppActivity after teardown", tag = "MAIN")
                launchCarAppActivity()
            }
        }, 2000)
    }

    /**
     * Unregisters the USB attach/detach receiver.
     */
    private fun unregisterUsbHotplugReceiver() {
        try {
            unregisterReceiver(usbHotplugReceiver)
            logInfo("[USB_HOTPLUG] Unregistered USB attach/detach receiver", tag = "MAIN")
        } catch (e: IllegalArgumentException) {
            // Receiver was not registered or already unregistered
            logWarn("[USB_HOTPLUG] Receiver already unregistered: ${e.message}", tag = "MAIN")
        }
    }
}

/** Debug-only system property that fakes a streaming session; see [CarlinkApp]. */
private const val DEBUG_FORCE_PROJECTION_PROP = "debug.carlink.force_projection"

/** Poll interval for [DEBUG_FORCE_PROJECTION_PROP] (debug builds only). */
private const val DEBUG_PROP_POLL_MS = 500L

/**
 * Compose root: the dashboard is the base UI, the projection video is an exclusive overlay.
 *
 * WHAT THE USER SEES
 * - Default (cold start, adapter search, phone pairing, after a session ends): the dashboard
 *   ([SettingsScreen]) — full-screen, opaque.
 * - While a session is STREAMING: the projection ([MainScreen]'s SurfaceView) — full-screen,
 *   covering the dashboard completely. One or the other is on screen, never a blend.
 * - REQUEST_HOST_UI from the phone (CarPlay's car button / AA's exit-to-host) while streaming:
 *   the projection is dismissed and the dashboard shows again, with a primary "Return to
 *   CarPlay / Android Auto" button (and Back) to re-show it. The adapter session is untouched
 *   either way. When nothing is streaming the request is a no-op — the dashboard is already
 *   what's on screen.
 *
 * HOW IT IS COMPOSED (load-bearing: the visible order is the inverse of the composition order)
 * - [MainScreen] is ALWAYS in composition, at the bottom of the Box, for the whole life of
 *   [carlinkManager]. Its SurfaceView must never be disposed by navigation: that destroys the
 *   Surface under a running MediaCodec ("BufferQueue has been abandoned"). It is "shown" purely
 *   by the dashboard getting out of the way.
 * - The dashboard is composed above it whenever [showProjection] is false, and removed while the
 *   projection covers it. Removal also resets its page/modal state, so every reveal lands on the
 *   dashboard home. The swap is an instant cut, not a fade: an alpha animation over a SurfaceView
 *   is a crossfade with the live video plane and the return button would reflow mid-fade.
 * - SurfaceView z-order is the default (behind the window, hole-punched). An opaque Compose
 *   Surface drawn after the hole in the same window hides the video plane; removing it reveals
 *   the plane. This is the mechanism the previous settings-over-video overlay already relied on,
 *   with the roles swapped — no setZOrderOnTop / setZOrderMediaOverlay.
 *
 * STATE
 * - [connectionState] mirrors the manager's state the moment [MainScreen]'s callback fires (the
 *   dashboard's own 1 Hz SessionSnapshot poll is too slow to switch screens on).
 * - [projectionDismissed] is the "show me the host UI" latch; cleared whenever the session leaves
 *   STREAMING so the next session's video appears on its own.
 * - Both survive recomposition via remember{} but are discarded on manager rebuild, because
 *   CarlinkApp is gated by `if (manager != null)` at setContent — a tier-2 reinit lands back on
 *   the dashboard. Intentional UX.
 *
 * DEBUG HOOK (debug builds only; no-op in release): on an adapter-less emulator,
 * `adb shell setprop debug.carlink.force_projection 1` makes the UI behave as if a session were
 * STREAMING (the empty SurfaceView covers the dashboard); `... host_ui` additionally fires one
 * simulated REQUEST_HOST_UI when the value changes to it; `... 0` clears the override.
 */
@Suppress("LongParameterList", "LongMethod")
@Composable
fun CarlinkApp(
    carlinkManager: CarlinkManager,
    fileLogManager: FileLogManager?,
    displayMode: DisplayMode,
    onResetCluster: () -> Unit,
    onReinitForDisplayMode: (DisplayMode) -> Unit = {},
    onResetConnection: () -> Unit = {},
) {
    var connectionState by remember(carlinkManager) { mutableStateOf(carlinkManager.state) }
    var projectionDismissed by remember(carlinkManager) { mutableStateOf(false) }
    var debugForcedStreaming by remember(carlinkManager) { mutableStateOf(false) }

    val streaming = connectionState == CarlinkManager.State.STREAMING || debugForcedStreaming
    val showProjection = streaming && !projectionDismissed

    // Video surface state is owned here (not inside MainScreen) so the backdrop capture below
    // can read the live Surface. MainScreen wires it to its VideoSurface.
    val surfaceState = rememberVideoSurfaceState()

    // Frozen-frame backdrop for the dashboard when it is revealed over a LIVE session: PixelCopy
    // one frame of the video surface and let SettingsScreen draw it blurred. Null when there is
    // no session (dashboard stays opaque) or the copy fails (also opaque — never a live
    // bleed-through). The SurfaceView is an HWC overlay and can't be GPU-blurred live; a static
    // bitmap can.
    var sessionBackdrop by remember(carlinkManager) { mutableStateOf<ImageBitmap?>(null) }

    // The phone asked for the host UI. Reveal the dashboard — but only when the projection is
    // actually covering it. Otherwise there is nothing to reveal and the request is a no-op; it
    // must NOT latch, or a request during DEVICE_CONNECTED would suppress the video when
    // STREAMING arrives moments later.
    val hostUiRequested: () -> Unit =
        remember(carlinkManager) {
            {
                val covering =
                    (connectionState == CarlinkManager.State.STREAMING || debugForcedStreaming) &&
                        !projectionDismissed
                if (covering) {
                    logInfo("[UI_NAV] Host UI requested: dismissing projection, revealing dashboard", tag = "UI")
                    projectionDismissed = true
                } else {
                    logInfo("[UI_NAV] Host UI requested while dashboard already visible — no-op", tag = "UI")
                }
            }
        }

    // Re-show a dismissed projection (dashboard button and Back share this).
    val returnToProjection: () -> Unit =
        remember(carlinkManager) {
            {
                logInfo("[UI_NAV] Returning to projection", tag = "UI")
                projectionDismissed = false
                // The SurfaceView was fully occluded while dismissed; SurfaceFlinger may have
                // stopped consuming its frames and stalled the codec's BufferQueue. Flush and
                // request a keyframe — only HERE, never on plain STREAMING entry, where a flush
                // would eat the session's first IDR. (No-op unless the manager is STREAMING.)
                carlinkManager.recoverVideoFromOverlay()
            }
        }

    // Session ended (or a reinit started): clear the latch so the next session's video shows
    // on its own.
    LaunchedEffect(streaming) {
        if (!streaming && projectionDismissed) {
            logInfo("[UI_NAV] Session left STREAMING while dismissed — clearing dismissal", tag = "UI")
            projectionDismissed = false
        }
    }

    // Screen-change log + backdrop lifecycle. Keyed on `streaming` too so a backdrop captured
    // for a session that then ends while the dashboard is up is dropped, not left behind.
    LaunchedEffect(showProjection, streaming) {
        logInfo(
            "[UI_NAV] Active screen: ${if (showProjection) "Projection (video overlay)" else "Dashboard"}" +
                " (streaming=$streaming, dismissed=$projectionDismissed)",
            tag = "UI",
        )
        sessionBackdrop =
            if (!showProjection && streaming) captureSurfaceBitmap(surfaceState) else null
    }

    if (BuildConfig.DEBUG) {
        LaunchedEffect(carlinkManager) {
            var last: String? = null
            while (true) {
                val value = DebugProps.get(DEBUG_FORCE_PROJECTION_PROP)
                if (value != last) {
                    if (last != null || value != null) {
                        logWarn("[UI_DEBUG] $DEBUG_FORCE_PROJECTION_PROP=${value ?: "(unset)"}", tag = "UI")
                    }
                    debugForcedStreaming = value == "1" || value == "host_ui"
                    if (value == "host_ui") hostUiRequested()
                    last = value
                }
                delay(DEBUG_PROP_POLL_MS)
            }
        }
    }

    // Back while the dashboard covers a live session returns to the projection — the same
    // thing Back did when the dashboard was the overlay. On the plain dashboard (no session)
    // and on the projection itself, Back keeps its default (leave the activity), unchanged.
    // Composed before SettingsScreen so its own Logs-page BackHandler still takes precedence.
    BackHandler(enabled = streaming && projectionDismissed) {
        logInfo("[UI_NAV] Back pressed on dashboard over live session", tag = "UI")
        returnToProjection()
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // ALWAYS composed — see KDoc. Visible only when nothing is drawn over it.
        MainScreen(
            carlinkManager = carlinkManager,
            displayMode = displayMode,
            onConnectionStateChanged = { connectionState = it },
            onHostUiRequested = hostUiRequested,
            surfaceState = surfaceState,
        )

        // Dashboard: the base UI, drawn over the SurfaceView whenever the projection isn't
        // meant to be on screen. Removed (not hidden) while the projection covers it.
        if (!showProjection) {
            SettingsScreen(
                carlinkManager = carlinkManager,
                fileLogManager = fileLogManager,
                onResetCluster = onResetCluster,
                // Non-null only when a live session is hidden behind the dashboard.
                onReturnToProjection = if (streaming) returnToProjection else null,
                onReinitForDisplayMode = onReinitForDisplayMode,
                onResetConnection = onResetConnection,
                sessionBackdrop = sessionBackdrop,
            )
        }
    }
}
