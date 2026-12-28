package xyz.orachen.health.panel

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.util.Base64
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import android.provider.Settings
import android.text.InputType
import android.view.MotionEvent
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.health.connect.client.PermissionController
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.TimeZone
import java.util.concurrent.Executors

private const val panelHost = "health-panel.local"
private const val panelHome = "https://$panelHost/"
private val worker = Executors.newSingleThreadExecutor()

class PanelActivity : AppCompatActivity() {
    private lateinit var web: WebView
    private lateinit var database: File
    private var rootContainer: FrameLayout? = null
    private var bootOverlay: View? = null
    private val hideBootOverlay = Runnable { PanelBootOverlay.dismiss(bootOverlay) }
    private var lastInsetsPx = intArrayOf(0, 0, 0, 0)
    private var isDarkUi = false
    private var themePreference = "system"
    private var pendingExport: String? = null
    private var pendingPanelExport: PanelExport? = null
    private var pendingTcxZipExport = false
    private var pendingEcgExportFile: String? = null
    private var ecgPickerLaunched = false
    private var inProgress = false
    private var progressDialog: AlertDialog? = null
    private var watchKeepAliveStage: String? = null
    private var openNotificationAccessAfterWatchPermissions = false
    private lateinit var backCallback: OnBackPressedCallback
    private lateinit var ai: AiController
    private lateinit var hc: HealthConnectController
    private lateinit var updater: PanelUpdateController
    private var lastSyncRevision = -1
    private val watchSync: WatchConnectSyncController by lazy {
        WatchConnectSyncController(applicationContext) {
            runOnUiThread {
                if (!isDestroyed && !isFinishing) {
                    watchPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
                }
            }
        }
    }

    private val hcPermissionLauncher = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract(),
    ) { _ -> if (::hc.isInitialized) hc.onPermissionsResult() }

    private val watchInteropPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        finishWatchInteropPermissionRequest()
    }

    private val watchCallPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        WatchAutoSyncService.callSettingsChanged(applicationContext)
        if (::web.isInitialized && !isDestroyed) {
            web.evaluateJavascript("window.__onWatchCallPermissionResult?.()", null)
        }
    }

    private val watchNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (::web.isInitialized && !isDestroyed) {
            web.evaluateJavascript(
                "window.__onWatchNotificationPermissionResult?.($granted)",
                null,
            )
        }
    }

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) inspectSource(uri)
    }

    private val historyPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !PanelSyncManager.startHistory(applicationContext, document = uri)) {
            notifyUser("请在互联模式下等待当前同步完成后重试")
        }
    }

    private val watchPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        watchSync.onPermissionResult(granted)
    }

    private val customBackgroundImagePicker = registerForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri != null) {
            notifyUser("正在处理背景图片…")
            worker.execute {
                val dataUrl = runCatching {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    contentResolver.openInputStream(uri)?.use {
                        BitmapFactory.decodeStream(it, null, bounds)
                    }
                    var sample = 1
                    val maxSide = 1280
                    while (bounds.outWidth / sample > maxSide * 2 || bounds.outHeight / sample > maxSide * 2) {
                        sample *= 2
                    }
                    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                    val decoded = contentResolver.openInputStream(uri)?.use {
                        BitmapFactory.decodeStream(it, null, opts)
                    } ?: return@runCatching null
                    val scaled = if (decoded.width > maxSide || decoded.height > maxSide) {
                        val ratio = maxSide.toFloat() / maxOf(decoded.width, decoded.height).toFloat()
                        val nw = (decoded.width * ratio).toInt().coerceAtLeast(1)
                        val nh = (decoded.height * ratio).toInt().coerceAtLeast(1)
                        Bitmap.createScaledBitmap(decoded, nw, nh, true).also {
                            if (it !== decoded) decoded.recycle()
                        }
                    } else {
                        decoded
                    }
                    val baos = java.io.ByteArrayOutputStream()
                    scaled.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                    scaled.recycle()
                    "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                }.getOrNull()
                if (dataUrl.isNullOrEmpty()) {
                    notifyUser("无法读取这张图片，请换一张图片重试")
                } else {
                    val quoted = JSONObject.quote(dataUrl)
                    runOnUiThread {
                        if (::web.isInitialized && !isDestroyed) {
                            web.evaluateJavascript(
                                "window.__onCustomBackgroundPicked?.($quoted)",
                                null,
                            )
                        }
                    }
                }
            }
        }
    }

    private val watchDeviceImagePicker = registerForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri != null) {
            notifyUser("正在处理手表图片…")
            worker.execute {
                val saved = runCatching {
                    WatchDeviceSpaceImage.saveFromUri(applicationContext, uri)
                }.getOrDefault(false)
                notifyUser(
                    if (saved) "手表图片已更新，设备空间会在下次刷新时显示"
                    else "无法使用这张图片，请换一张清晰的 JPG、PNG 或 WebP 图片",
                )
                if (saved) runOnUiThread {
                    if (::web.isInitialized && !isDestroyed) {
                        web.evaluateJavascript(
                            "window.__refreshWatchDeviceSpaceImage?.()",
                            null,
                        )
                    }
                }
            }
        }
    }

    private val watchKeepAliveSettings = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        when (watchKeepAliveStage) {
            "battery" -> {
                WatchKeepAlive.finishRequest(applicationContext)
                watchKeepAliveStage = null
                refreshWatchKeepAliveUi()
            }
            "application" -> {
                watchKeepAliveStage = null
                refreshWatchKeepAliveUi()
            }
            else -> refreshWatchKeepAliveUi()
        }
    }

    private val watchDiagnosticExporter = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri == null) {
            WatchDiagnosticLog.info(
                applicationContext,
                "diagnostics",
                "export_cancelled",
            )
            return@registerForActivityResult
        }
        worker.execute {
            val exported = runCatching {
                WatchDiagnosticLog.info(
                    applicationContext,
                    "diagnostics",
                    "export_started",
                )
                val bytes = WatchDiagnosticLog.exportText(applicationContext)
                    .toByteArray(Charsets.UTF_8)
                require(bytes.size <= DiagnosticLogStore.MAX_FILE_BYTES)
                (contentResolver.openOutputStream(uri, "wt") ?: throw IOException())
                    .use { it.write(bytes) }
                true
            }
            if (exported.isSuccess) {
                WatchDiagnosticLog.info(
                    applicationContext,
                    "diagnostics",
                    "export_completed",
                    mapOf("success" to true),
                )
                notifyUser("诊断日志已导出（已脱敏）")
            } else {
                WatchDiagnosticLog.error(
                    applicationContext,
                    "diagnostics",
                    "export_failed",
                    exported.exceptionOrNull(),
                    mapOf("success" to false),
                )
                notifyUser("无法保存诊断日志")
            }
        }
    }

    private val exporter = registerForActivityResult(ActivityResultContracts.CreateDocument("application/gpx+xml")) { uri ->
        val query = pendingExport
        pendingExport = null
        if (uri != null && query != null) worker.execute {
            val written = runCatching {
                val result = api("/api/v1/dashboard/workout.gpx", query)
                if (result.getInt(0) != 200) throw IOException()
                val out = contentResolver.openOutputStream(uri) ?: throw IOException()
                out.use { it.write(result.getString(3).toByteArray(Charsets.UTF_8)) }
            }.isSuccess
            notifyUser(if (written) "已导出 GPX 路线" else "无法保存 GPX 文件")
        }
    }

    private val databaseExporter = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri -> finishPanelExport(uri) }

    private val zipExporter = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri -> finishPanelExport(uri) }

    private val tcxZipExporter = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri -> finishTcxZipExport(uri) }

    private val keyExporter = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri -> finishPanelExport(uri) }

    private val ecgExporter = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val file = pendingEcgExportFile?.let { File(cacheDir, it) }
        pendingEcgExportFile = null
        ecgPickerLaunched = false
        val uri = result.data?.data
        if (file != null) worker.execute {
            try {
                if (uri != null) {
                    val written = runCatching {
                        (contentResolver.openOutputStream(uri, "wt") ?: throw IOException()).use { output ->
                            file.inputStream().use { it.copyTo(output) }
                        }
                    }.isSuccess
                    notifyUser(if (written) "心电图已导出" else "无法保存心电图报告")
                }
            } finally {
                file.delete()
            }
        }
    }

    private fun finishPanelExport(uri: Uri?) {
        val selection = pendingPanelExport
        pendingPanelExport = null
        if (uri == null || selection == null) return
        notifyUser("正在准备导出…")
        PanelSyncManager.queueFileOperation {
            val saved = runCatching { selection.write(applicationContext, uri) }
            notifyUser(if (saved.isSuccess) saved.getOrNull() ?: "已保存导出文件"
                else (saved.exceptionOrNull() as? SyncError)?.message ?: "导出失败，请检查数据、Root 权限和存储空间")
        }
    }

    private fun finishTcxZipExport(uri: Uri?) {
        pendingTcxZipExport = false
        if (uri == null) return
        val appContext = applicationContext
        notifyUser("正在打包全部运动为 TCX 压缩包…")
        PanelSyncManager.queueFileOperation {
            var wroteOutput = false
            val result = runCatching {
                val tmp = File.createTempFile("panel-export-tcx-", ".zip", appContext.cacheDir)
                try {
                    val statsRaw = panelPython(appContext)
                        .callAttr("export_workouts_tcx_zip", database.path, tmp.absolutePath)
                        .toString()
                    val stats = JSONObject(statsRaw)
                    val count = stats.optInt("count", 0)
                    if (count <= 0) {
                        runCatching { appContext.contentResolver.delete(uri, null, null) }
                        return@runCatching "没有可导出的运动记录，请先同步体能训练"
                    }
                    val out = appContext.contentResolver.openOutputStream(uri, "wt")
                        ?: throw IOException("无法写入目标文件")
                    out.use { output -> tmp.inputStream().use { input -> input.copyTo(output) } }
                    wroteOutput = true
                    val withTrack = stats.optInt("with_track", 0)
                    "已导出 $count 条运动 TCX（含轨迹 $withTrack 条）压缩包"
                } finally {
                    tmp.delete()
                }
            }
            if (result.isFailure && !wroteOutput) {
                runCatching { appContext.contentResolver.delete(uri, null, null) }
            }
            notifyUser(result.getOrElse { error ->
                android.util.Log.w("PanelExport", "TCX batch export failed", error)
                "批量导出 TCX 失败，请稍后重试"
            })
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val preferences = getSharedPreferences("panel_prefs", Context.MODE_PRIVATE)
        val theme = PanelThemePolicy.resolve(
            preferences.getString("ui_theme_mode", null),
            preferences.getString("ui_theme", null),
            systemNightMode(),
        )
        themePreference = theme.mode
        isDarkUi = theme.dark
        super.onCreate(savedInstanceState)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        applySystemBarAppearance(isDarkUi)
        database = File(noBackupFilesDir, "panel.sqlite")
        ai = AiController(
            applicationContext,
            { name, arguments ->
                try {
                    panelPython(applicationContext).callAttr("mcp_read", database.path, name, arguments.toString()).toString()
                } catch (error: Exception) {
                    android.util.Log.w("AiTools", "tool $name failed with $arguments", error)
                    throw error
                }
            },
            { panelPython(applicationContext).callAttr("training_profile", database.path).toString() },
        ) { event ->
            runOnUiThread {
                if (!isDestroyed && !isFinishing && ::web.isInitialized) {
                    web.evaluateJavascript("window.__onAiEvent && window.__onAiEvent($event)", null)
                }
            }
        }
        hc = HealthConnectController(
            applicationContext,
            { sinceMs -> panelPython(applicationContext).callAttr("health_connect_export", database.path, sinceMs).toString() },
            { permissions ->
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) runCatching { hcPermissionLauncher.launch(permissions) }
                }
            },
        ) { event ->
            runOnUiThread {
                if (!isDestroyed && !isFinishing && ::web.isInitialized) {
                    web.evaluateJavascript("window.__onHcEvent && window.__onHcEvent($event)", null)
                }
            }
        }
        updater = PanelUpdateController(
            applicationContext,
            { url ->
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) {
                        runCatching {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        }.onFailure { notifyUser("无法打开外部浏览器") }
                    }
                }
            },
        ) { event ->
            runOnUiThread {
                if (!isDestroyed && !isFinishing && ::web.isInitialized) {
                    web.evaluateJavascript("window.__onUpdateEvent && window.__onUpdateEvent($event)", null)
                }
            }
        }
        pendingExport = savedInstanceState?.getString("pendingGpx")
        pendingEcgExportFile = savedInstanceState?.getString("pendingEcgExportFile")
        ecgPickerLaunched = pendingEcgExportFile != null
        pendingPanelExport = savedInstanceState?.getString("pendingPanelExport")?.let(PanelExport::valueOf)
        pendingTcxZipExport = savedInstanceState?.getBoolean("pendingTcxZipExport", false) ?: false
        backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                if (::web.isInitialized) {
                    web.evaluateJavascript(NativeBackBridge.BACK_PRESS_JS, null)
                } else {
                    finish()
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, backCallback)
        configurePanel()
        val root = FrameLayout(this).apply {
            setBackgroundColor(if (isDarkUi) Color.BLACK else Color.parseColor("#F2F2F7"))
            addView(web, FrameLayout.LayoutParams(-1, -1))
        }
        rootContainer = root
        PanelBootOverlay.create(this, isDarkUi).also { overlay ->
            bootOverlay = overlay
            root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
            overlay.postDelayed(hideBootOverlay, 8_000L)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.setPadding(0, 0, 0, 0)
            lastInsetsPx = intArrayOf(safe.top, safe.right, safe.bottom, safe.left)
            pushSafeInsetsToWeb()
            insets
        }
        setContentView(root)
        applySystemBarAppearance(isDarkUi)
        ViewCompat.requestApplyInsets(root)
        if (savedInstanceState == null || web.restoreState(savedInstanceState) == null) web.loadUrl(panelHome)
    }

    override fun onStart() {
        super.onStart()
        WatchDiagnosticLog.attach(applicationContext)
        WatchDiagnosticLog.info(
            applicationContext,
            "panel",
            "session_started",
            mapOf("android_api" to Build.VERSION.SDK_INT),
        )
        PanelSyncManager.setListener(applicationContext) { state ->
            runOnUiThread {
                if (!isDestroyed && !isFinishing) {
                    pushSyncStateToWeb(state)
                    val dataChanged = lastSyncRevision >= 0 && state.revision > lastSyncRevision && !state.busy
                    lastSyncRevision = state.revision
                    if (dataChanged && ::ai.isInitialized) ai.maybeAutoUpdate(dataChanged = true)
                    if (dataChanged && ::ai.isInitialized) ai.maybeAutoPlanCheck(dataChanged = true)
                    if (dataChanged && ::hc.isInitialized) hc.maybeAutoWrite()
                }
            }
        }
        PanelSyncManager.onAppStart(applicationContext)
        WatchPlatformCapabilityDetector.reconcileFeatures(applicationContext)
        WatchAutoSyncService.start(applicationContext)
        WatchAutoSyncService.refreshHealthOnForeground(applicationContext)
        if (::web.isInitialized && PanelSyncManager.currentState(applicationContext).independent) {
            web.evaluateJavascript("window.__onWatchPanelForeground?.()", null)
        }
    }

    override fun onStop() {
        PanelSyncManager.setListener(applicationContext, null)
        super.onStop()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (themePreference != "system") return
        val dark = (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        applySystemBarAppearance(dark)
        if (::web.isInitialized && !isDestroyed) {
            web.evaluateJavascript(
                "window.__onSystemAppearanceChanged?.($dark)",
                null,
            )
        }
    }

    private fun launchWatchKeepAliveSettings() {
        watchKeepAliveStage = "battery"
        try {
            watchKeepAliveSettings.launch(WatchKeepAlive.requestIntent(applicationContext))
            return
        } catch (_: RuntimeException) {}
        try {
            watchKeepAliveSettings.launch(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            )
        } catch (_: RuntimeException) {
            watchKeepAliveStage = null
            WatchKeepAlive.finishRequest(applicationContext)
            refreshWatchKeepAliveUi()
            notifyUser("无法打开系统电池优化设置，请在系统设置中允许 Health Panel 后台运行")
        }
    }

    private fun launchWatchKeepAliveApplicationSettings() {
        if (!WatchPlatformCapabilityDetector.read(applicationContext).colorOs) {
            watchKeepAliveStage = null
            refreshWatchKeepAliveUi()
            return
        }
        watchKeepAliveStage = "application"
        WatchDiagnosticLog.info(
            applicationContext,
            "keepalive",
            "background_settings_opened",
        )
        try {
            watchKeepAliveSettings.launch(
                WatchKeepAlive.backgroundSettingsIntent(applicationContext),
            )
        } catch (_: RuntimeException) {
            watchKeepAliveStage = null
            refreshWatchKeepAliveUi()
            notifyUser("无法打开应用设置，请在系统设置中手动配置 HP 后台运行")
        }
    }

    private fun refreshWatchKeepAliveUi() {
        if (::web.isInitialized && !isDestroyed) {
            web.evaluateJavascript("window.__refreshWatchKeepAlive?.()", null)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        web.saveState(outState)
        pendingExport?.let { outState.putString("pendingGpx", it) }
        if (ecgPickerLaunched) pendingEcgExportFile?.let { outState.putString("pendingEcgExportFile", it) }
        pendingPanelExport?.let { outState.putString("pendingPanelExport", it.name) }
        outState.putBoolean("pendingTcxZipExport", pendingTcxZipExport)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        bootOverlay?.removeCallbacks(hideBootOverlay)
        watchSync.stop()
        if (::ai.isInitialized) ai.shutdown()
        if (::hc.isInitialized) hc.shutdown()
        progressDialog?.dismiss()
        if (::web.isInitialized) {
            web.removeJavascriptInterface("__panelNative")
            (web.parent as? FrameLayout)?.removeView(web)
            web.destroy()
        }
        super.onDestroy()
    }

    private fun systemNightMode(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun applySystemBarAppearance(dark: Boolean) {
        isDarkUi = dark
        val barStyle = if (dark) {
            SystemBarStyle.dark(Color.TRANSPARENT)
        } else {
            SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        }
        enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
        window.isNavigationBarContrastEnforced = false
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
        val bg = if (dark) Color.BLACK else Color.parseColor("#F2F2F7")
        window.decorView.setBackgroundColor(bg)
        rootContainer?.setBackgroundColor(bg)
        if (::web.isInitialized) web.setBackgroundColor(bg)
    }

    private fun pushSafeInsetsToWeb() {
        if (!::web.isInitialized) return
        val (top, right, bottom, left) = lastInsetsPx
        web.evaluateJavascript(
            "window.__applySafeAreaInsets && window.__applySafeAreaInsets($top,$right,$bottom,$left)",
            null,
        )
    }

    private fun pushSyncStateToWeb(state: PanelSyncManager.SyncState) {
        if (!::web.isInitialized) return
        val json = state.toJson()
        web.evaluateJavascript("window.__onLocalSyncStatus && window.__onLocalSyncStatus($json)", null)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configurePanel() {
        web = WebView(this).apply {
            setBackgroundColor(if (isDarkUi) Color.BLACK else Color.parseColor("#F2F2F7"))
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
            overScrollMode = View.OVER_SCROLL_NEVER
            // Chromium coalesces DOM touchmove events during compositor scrolling.
            // Keep only the latest native sample and at most one outstanding delivery.
            var latestX = 0f
            var latestY = 0f
            var dirty = false
            var scheduled = false
            var inFlight = false
            fun scheduleLightSample() {
                if (!dirty || scheduled || inFlight) return
                scheduled = true
                postOnAnimation {
                    scheduled = false
                    if (!dirty || width <= 0 || height <= 0 || !isAttachedToWindow) return@postOnAnimation
                    dirty = false
                    inFlight = true
                    evaluateJavascript("window.__panelLightSample?.(${latestX / width},${latestY / height})") {
                        inFlight = false
                        scheduleLightSample()
                    }
                }
            }
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_MOVE && event.pointerCount == 1 &&
                    event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER) {
                    latestX = event.x
                    latestY = event.y
                    dirty = true
                    scheduleLightSample()
                } else {
                    dirty = false
                }
                false
            }
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.setSupportZoom(false)
            settings.mediaPlaybackRequiresUserGesture = true
            clearCacheIfAppUpgraded(this)
            addJavascriptInterface(PanelNativeBridge(), "__panelNative")
            webViewClient = object : WebViewClient() {
                // WebView also finishes same-document history updates. A card tap
                // does both replaceState and pushState, neither loads a new page.
                private var needsPageSetup = true

                override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    needsPageSetup = true
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    super.onPageFinished(view, url)
                    if (!needsPageSetup) return
                    needsPageSetup = false
                    pushSafeInsetsToWeb()
                    pushSyncStateToWeb(PanelSyncManager.currentState(applicationContext))
                    view.evaluateJavascript(NativeBackBridge.SYNC_STATE_JS, null)
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val uri = request.url
                    if (!uri.localPanel()) return true
                    if (!request.isForMainFrame) return false
                    return when (uri.path) {
                        "/local/import" -> {
                            launchManualImportPicker()
                            true
                        }
                        "/api/v1/dashboard/workout.gpx" -> {
                            exportRoute(uri)
                            true
                        }
                        null, "/", "/index.html" -> false
                        else -> true
                    }
                }

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    val uri = request.url
                    if (!uri.localPanel()) {
                        return if (request.method == "GET" && uri.allowedMapTile()) null
                        else response(403, "text/plain", "Blocked")
                    }
                    val path = uri.path ?: "/"
                    if (path.startsWith("/api/v1/local/") && request.method in setOf("GET", "POST")) {
                        return handleLocalApi(path, uri)
                    }
                    if (request.method != "GET") return response(403, "text/plain", "Blocked")
                    if (path.startsWith("/api/v1/dashboard/")) {
                        return runCatching {
                            val result = api(path, uri.encodedQuery.orEmpty())
                            response(result.getInt(0), result.getString(1), result.getString(3))
                        }.getOrElse {
                            response(500, "application/json", """{"error":"离线面板暂时无法读取数据"}""")
                        }
                    }
                    return asset(path)
                }
            }
        }
    }

    private inner class PanelNativeBridge {
        @JavascriptInterface
        fun notifyPanelReady() = runOnUiThread {
            PanelBootOverlay.dismiss(bootOverlay)
        }

        @JavascriptInterface
        fun beginWatchConnectSync() = runOnUiThread {
            if (!isDestroyed && !isFinishing) watchSync.begin()
        }

        @JavascriptInterface
        fun beginWatchPullSync() = runOnUiThread {
            if (!isDestroyed && !isFinishing) watchSync.begin(fromPull = true)
        }

        @JavascriptInterface
        fun recordWatchPullRefresh(result: String) {
            if (result !in setOf("refreshed", "deferred", "failed")) return
            WatchDiagnosticLog.info(
                applicationContext,
                "connect",
                "dashboard_refresh",
                mapOf("operation" to "pull", "result" to result),
            )
        }

        @JavascriptInterface
        fun rebindWatchConnectSync() = runOnUiThread {
            if (!isDestroyed && !isFinishing) watchSync.rebind()
        }

        @JavascriptInterface
        fun watchConnectSyncState(): String = watchSync.stateJson()

        @JavascriptInterface
        fun selectWatchConnectSync(address: String) = runOnUiThread {
            if (!isDestroyed && !isFinishing) watchSync.selectDevice(address)
        }

        @JavascriptInterface
        fun dismissWatchConnectSync() = runOnUiThread {
            watchSync.dismiss()
        }

        @JavascriptInterface
        fun cancelWatchConnectSyncForModeSwitch() = runOnUiThread {
            watchSync.cancelForModeSwitch()
        }

        @JavascriptInterface
        fun cancelLocalSyncForModeSwitch(): String =
            PanelSyncManager.cancelSync(applicationContext).toJson()

        @JavascriptInterface
        fun checkPairedWatches() = beginWatchConnectSync()

        @JavascriptInterface
        fun watchFeatureSettings(): String =
            WatchFeaturePreferences.read(applicationContext).toString()

        @JavascriptInterface
        fun shouldShowWatchInteropPermissionIntro(): Boolean =
            WatchInteropPermissionOnboarding.shouldIntroduce(applicationContext)

        @JavascriptInterface
        fun dismissWatchInteropPermissionIntro() {
            WatchInteropPermissionOnboarding.markIntroduced(applicationContext)
        }

        @JavascriptInterface
        fun requestWatchInteropPermissions() = runOnUiThread {
            if (isDestroyed || isFinishing) return@runOnUiThread
            WatchInteropPermissionOnboarding.markIntroduced(applicationContext)
            val missing = WatchInteropPermissionOnboarding.missingRuntimePermissions(
                applicationContext,
            )
            openNotificationAccessAfterWatchPermissions =
                WatchInteropPermissionOnboarding.notificationAccessMissing(
                    applicationContext,
                )
            if (missing.isNotEmpty()) {
                watchInteropPermissions.launch(missing)
            } else {
                finishWatchInteropPermissionRequest()
            }
        }

        @JavascriptInterface
        fun watchNotificationPermissionGranted(): Boolean =
            Build.VERSION.SDK_INT < 33 ||
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED

        @JavascriptInterface
        fun watchCallPermissionState(): String =
            WatchCallMonitor.permissionStateJson(applicationContext)

        @JavascriptInterface
        fun requestWatchCallPermissions() = runOnUiThread {
            if (!isDestroyed && !isFinishing) requestWatchCallPermissionsIfNeeded(openListenerIfReady = true)
        }

        @JavascriptInterface
        fun requestWatchNotificationPermission() = runOnUiThread {
            if (isDestroyed || isFinishing) return@runOnUiThread
            if (watchNotificationPermissionGranted()) {
                web.evaluateJavascript(
                    "window.__onWatchNotificationPermissionResult?.(true)",
                    null,
                )
            } else {
                watchNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        @JavascriptInterface
        fun watchPlatformCapabilities(): String =
            WatchPlatformCapabilityDetector.stateJson(applicationContext)

        @JavascriptInterface
        fun lsposedScopeReloadState(): String =
            LsposedScopeReloader.stateJson()

        @JavascriptInterface
        fun reloadLsposedScopes(): Boolean =
            WatchPlatformCapabilityDetector.supports(applicationContext, "scope_reload") &&
                LsposedScopeReloader.request(applicationContext)

        @JavascriptInterface
        fun watchDeviceSpaceImagePreview(): String = runCatching {
            WatchDeviceSpaceImage.previewDataUrl(applicationContext)
        }.getOrDefault("")

        @JavascriptInterface
        fun watchDeviceSpaceImageIsCustom(): Boolean =
            WatchDeviceSpaceImage.isCustom(applicationContext)

        @JavascriptInterface
        fun watchDeviceSpaceImageIsCatalog(): Boolean =
            WatchDeviceSpaceImage.isCatalog(applicationContext)

        @JavascriptInterface
        fun refreshWatchDeviceImageFromCatalog(): Boolean {
            val app = applicationContext
            val device = WatchDevicePreferences.device(app) ?: return false
            return HuaweiHealthDeviceImageResolver.refreshAsync(app, device) {
                runOnUiThread {
                    if (::web.isInitialized && !isDestroyed && !isFinishing) {
                        web.evaluateJavascript(
                            "window.__refreshWatchDeviceSpaceImage?.()",
                            null,
                        )
                    }
                }
            }
        }

        @JavascriptInterface
        fun pickCustomBackgroundImage() = runOnUiThread {
            if (!isDestroyed && !isFinishing) {
                customBackgroundImagePicker.launch("image/*")
            }
        }

        @JavascriptInterface
        fun pickWatchDeviceImage() = runOnUiThread {
            if (!isDestroyed && !isFinishing &&
                WatchPlatformCapabilityDetector.supportsFeature(
                    applicationContext,
                    "device_space",
                )
            ) {
                watchDeviceImagePicker.launch("image/*")
            }
        }

        @JavascriptInterface
        fun resetWatchDeviceImage(): Boolean = runCatching {
            WatchDeviceSpaceImage.reset(applicationContext)
        }.getOrDefault(false)

        @JavascriptInterface
        fun huaweiHealthControlState(): String =
            HuaweiHealthControl.stateJson(applicationContext)

        @JavascriptInterface
        fun completeWatchHistory(fromFile: Boolean) {
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (inProgress || PanelSyncManager.currentState(applicationContext).busy) {
                    notifyUser("请等待当前操作完成")
                } else if (fromFile) {
                    historyPicker.launch(arrayOf("*/*"))
                } else if (!PanelSyncManager.startHistory(applicationContext)) {
                    notifyUser("请切换到互联模式后重试")
                }
            }
        }

        @JavascriptInterface
        fun setHuaweiHealthEnabled(enabled: Boolean): Boolean =
            HuaweiHealthControl.request(applicationContext, enabled)

        @JavascriptInterface
        fun watchKeepAliveState(): String =
            WatchKeepAlive.stateJson(applicationContext)

        @JavascriptInterface
        fun watchDiagnosticSummary(): String =
            WatchDiagnosticLog.summaryJson(applicationContext)

        @JavascriptInterface
        fun exportWatchDiagnostics() = runOnUiThread {
            if (isDestroyed || isFinishing) return@runOnUiThread
            runCatching {
                watchDiagnosticExporter.launch(WatchDiagnosticLog.suggestedFileName())
            }.onFailure { error ->
                WatchDiagnosticLog.error(
                    applicationContext,
                    "diagnostics",
                    "export_picker_failed",
                    error,
                )
                notifyUser("无法打开系统文件选择器")
            }
        }

        @JavascriptInterface
        fun requestWatchKeepAlive(): Boolean {
            if (isDestroyed || isFinishing) return false
            if (!WatchKeepAlive.prepare(applicationContext)) return false
            if (WatchKeepAlive.isBatteryOptimizationExempt(applicationContext)) {
                WatchKeepAlive.finishRequest(applicationContext)
                runOnUiThread {
                    refreshWatchKeepAliveUi()
                }
            } else {
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) launchWatchKeepAliveSettings()
                }
            }
            return true
        }

        @JavascriptInterface
        fun openWatchKeepAliveApplicationSettings() = runOnUiThread {
            if (!isDestroyed && !isFinishing) {
                launchWatchKeepAliveApplicationSettings()
            }
        }

        @JavascriptInterface
        fun watchNotificationApps(): String =
            WatchNotificationAppPreferences.stateJson(applicationContext)

        @JavascriptInterface
        fun setWatchNotificationApps(selection: String): Boolean =
            WatchNotificationAppPreferences.saveJson(applicationContext, selection)

        @JavascriptInterface
        fun watchNotificationManagement(): String =
            WatchNotificationManagementPreferences.stateJson(applicationContext)

        @JavascriptInterface
        fun setWatchNotificationManagement(settings: String): Boolean {
            val saved = WatchNotificationManagementPreferences.saveJson(
                applicationContext,
                settings,
            )
            if (saved &&
                !WatchNotificationManagementPreferences.read(applicationContext).burstThrottleEnabled
            ) {
                WatchNotificationQueue.burstThrottle.clear()
            }
            return saved
        }

        @JavascriptInterface
        fun watchGameFlashbackSettings(): String =
            WatchGameFlashbackPreferences.stateJson(applicationContext)

        @JavascriptInterface
        fun setWatchGameFlashbackLeadSeconds(seconds: Int): Boolean {
            val saved = WatchGameFlashbackPreferences.saveLeadSeconds(
                applicationContext,
                seconds,
            )
            if (saved) WatchGameFlashbackManager.onLeadSecondsChanged(applicationContext)
            return saved
        }

        @JavascriptInterface
        fun watchWifiState(): String = WatchWifiBridge.stateJson(applicationContext)

        @JavascriptInterface
        fun beginWatchWifiScan(): Boolean =
            WatchWifiBridge.beginScan(applicationContext)

        @JavascriptInterface
        fun syncWatchWifiNetworks(selection: String): Boolean {
            if (selection.length > 16_000) return false
            val ids = runCatching {
                val array = org.json.JSONArray(selection)
                buildList {
                    for (index in 0 until array.length()) {
                        array.optString(index).takeIf { it.isNotBlank() }?.let(::add)
                    }
                }
            }.getOrNull() ?: return false
            return WatchWifiBridge.enqueueSelected(applicationContext, ids)
        }

        @JavascriptInterface
        fun clearWatchWifiCatalog() {
            WatchWifiBridge.clearCatalog()
        }

        @JavascriptInterface
        fun clearWatchWifiQueue(): Boolean {
            WatchWifiSyncQueue.clear()
            return true
        }

        @JavascriptInterface
        fun watchSleepLinkSettings(): String =
            WatchSleepLinkPreferences.statusJson(applicationContext).toString()

        @JavascriptInterface
        fun watchSleepVideoApps(): String =
            WatchSleepVideoApps.catalogJson(
                applicationContext,
                WatchSleepLinkPreferences.read(applicationContext).customVideoPackages,
            ).toString()

        @JavascriptInterface
        fun setWatchSleepLinkSettings(settings: String): Boolean {
            val saved = WatchSleepLinkPreferences.saveJson(applicationContext, settings)
            if (saved) WatchAutoSyncService.sleepSettingsChanged(applicationContext)
            return saved
        }

        @JavascriptInterface
        fun openWatchSleepPolicyAccess() = runOnUiThread {
            if (!isDestroyed && !isFinishing) {
                runCatching {
                    startActivity(
                        Intent("android.settings.NOTIFICATION_POLICY_ACCESS_SETTINGS"),
                    )
                }
            }
        }

        @JavascriptInterface
        fun openWatchSleepMediaAccess() = runOnUiThread {
            if (!isDestroyed && !isFinishing) {
                runCatching {
                    startActivity(
                        Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"),
                    )
                }
            }
        }

        @JavascriptInterface
        fun watchNotificationReminderMode(): String =
            WatchNotificationReminderPreferences.read(applicationContext).wireValue

        @JavascriptInterface
        fun setWatchNotificationReminderMode(mode: String): Boolean =
            WatchNotificationReminderPreferences.saveWire(applicationContext, mode)

        @JavascriptInterface
        fun watchBatteryAlerts(): String = JSONObject(
            WatchBatteryAlertPreferences.stateJson(applicationContext),
        ).put(
            "notification_access",
            WatchBatteryAlertEngine.notificationAccess(applicationContext),
        ).toString()

        @JavascriptInterface
        fun setWatchBatteryAlerts(settings: String): Boolean {
            val saved = WatchBatteryAlertPreferences.saveJson(applicationContext, settings)
            if (saved) {
                WatchAutoSyncService.batterySettingsChanged(applicationContext)
                val current = WatchBatteryAlertPreferences.read(applicationContext)
                if (!current.anyEnabled) {
                    WatchBatteryAlertEngine.clearPendingWatchAlerts()
                }
                if (current.watchesNeedSampling &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread {
                        if (!isDestroyed && !isFinishing) {
                            showWatchNotificationPermissionPrompt()
                        }
                    }
                }
            }
            return saved
        }

        @JavascriptInterface
        fun watchWeatherStatus(): String = WatchWeatherSync.status(applicationContext)

        @JavascriptInterface
        fun setWatchFeatureSetting(key: String, enabled: Boolean): Boolean {
            if (enabled &&
                !WatchPlatformCapabilityDetector.supportsFeature(applicationContext, key)
            ) {
                return false
            }
            val saved = WatchFeaturePreferences.set(applicationContext, key, enabled)
            if (saved) {
                WatchDiagnosticLog.info(
                    applicationContext,
                    "feature",
                    "feature_changed",
                    mapOf(
                        "feature" to key,
                        "enabled" to enabled,
                    ),
                )
            }
            val serviceWasRunning = WatchAutoSyncService.running
            val watchKeys = setOf(
                "background_sync",
                "notification_bridge",
                "call_bridge",
                "alarm_bridge",
                "timer_bridge",
                "calendar_bridge",
                "device_space",
                "game_flashback",
                "wifi_sync",
                "music_control",
            )
            if (saved && !enabled) {
                val disabledKind = when (key) {
                    "alarm_bridge" -> WatchReminderKind.ALARM
                    "timer_bridge" -> WatchReminderKind.TIMER
                    "calendar_bridge" -> WatchReminderKind.CALENDAR
                    else -> null
                }
                if (disabledKind != null) {
                    WatchReminderQueue.clearKind(disabledKind)
                    WatchAutoSyncService.syncNow(applicationContext)
                }
            }
            if (saved && key == "device_space") {
                WatchDeviceSpacePublisher.publishEnabled(applicationContext, enabled)
            }
            if (saved && key == "game_flashback") {
                WatchGameFlashbackManager.onFeatureChanged(applicationContext, enabled)
            }
            if (saved && key == "coloros_live") {
                WatchMediaLiveMonitor.onFeatureChanged(applicationContext, enabled)
            }
            if (saved && key == "weather_sync") WatchWeatherSync.reset(applicationContext)
            if (saved && key == "music_control") {
                WatchMusicControlBridge.onFeatureChanged(applicationContext, enabled)
                WatchAutoSyncService.musicSettingsChanged(applicationContext)
            }
            if (saved && key == "wifi_sync") {
                if (!enabled) WatchWifiSyncQueue.clear()
                WatchAutoSyncService.wifiSettingsChanged(applicationContext)
            }
            if (saved && key == "call_bridge") {
                if (!enabled) WatchCallQueue.bridge.clear()
                WatchAutoSyncService.callSettingsChanged(applicationContext)
                if (enabled) {
                    runOnUiThread {
                        if (!isDestroyed && !isFinishing) {
                            requestWatchCallPermissionsIfNeeded(openListenerIfReady = true)
                        }
                    }
                }
            }
            if (saved && key == "background_sync") {
                WatchAutoSyncService.healthScheduleChanged(applicationContext)
            }
            if (saved && key in watchKeys) {
                val preferences = WatchFeaturePreferences.read(applicationContext)
                val anyEnabled = watchKeys.any { preferences.optBoolean(it, false) }
                if (anyEnabled || WatchLiveWindowQueue.hasWork()) {
                    WatchAutoSyncService.start(applicationContext)
                } else {
                    WatchReminderQueue.clear()
                    WatchAutoSyncService.stop(applicationContext)
                }
            }
            if (saved && enabled && key == "device_space" && serviceWasRunning) {
                WatchAutoSyncService.syncNow(applicationContext)
            }
            if (saved && key in (
                    watchKeys - setOf(
                        "background_sync",
                        "call_bridge",
                        "coloros_live",
                        "game_flashback",
                        "wifi_sync",
                        "device_space",
                    )
                ) && enabled &&
                !WatchNotificationListener.isAccessGranted(applicationContext)
            ) {
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) {
                        runCatching {
                            startActivity(
                                Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"),
                            )
                        }
                    }
                }
            }
            return saved
        }

        @JavascriptInterface
        fun watchBackgroundStatus(): String =
            WatchDevicePreferences.status(
                applicationContext,
                WatchAutoSyncService.running,
            )
                .put("status_text", WatchAutoSyncService.statusText)
                .put(
                    "enabled",
                    WatchFeaturePreferences.read(applicationContext)
                        .optBoolean("background_sync", false),
                )
                .put(
                    "notification_access",
                    WatchNotificationListener.isAccessGranted(applicationContext),
                )
                .put(
                    "call_permissions",
                    JSONObject(WatchCallMonitor.permissionStateJson(applicationContext)),
                )
                .toString()

        @JavascriptInterface
        fun exportEcg(id: String, format: String, image: String) {
            val recordId = id.toLongOrNull()?.takeIf { it != 0L } ?: return
            if (format !in setOf("PNG", "PDF", "CSV") || image.length > 6_000_000) return
            runOnUiThread {
                if (isDestroyed || isFinishing || pendingEcgExportFile != null) return@runOnUiThread
                prepareEcgExport(recordId, format, image)
            }
        }

        @JavascriptInterface
        fun exportData(kind: String) = runOnUiThread {
            if (isDestroyed || isFinishing) return@runOnUiThread
            if (kind == "COPY_KEY") copyDatabaseKey()
            else PanelExport.entries.firstOrNull { it.name == kind }?.let(::launchPanelExport)
        }

        @JavascriptInterface
        fun exportWorkoutsTcx() = runOnUiThread {
            if (isDestroyed || isFinishing || pendingTcxZipExport) return@runOnUiThread
            pendingTcxZipExport = true
            PanelSyncManager.suppressNextAutoSync()
            runCatching {
                val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
                    .format(java.util.Date())
                tcxZipExporter.launch("hp_workouts_tcx_$stamp.zip")
            }.onFailure { error ->
                pendingTcxZipExport = false
                android.util.Log.w("PanelExport", "Unable to open TCX export picker", error)
                notifyUser("无法打开文件保存位置")
            }
        }

        @JavascriptInterface
        fun mcpState(): String {
            val config = PanelMcpSettings.config(applicationContext)
            val status = PanelMcpService.status
            val url = config.host()?.let { "http://$it:${config.port}/mcp" }
            return JSONObject().put("port", config.port).put("lan", config.lan)
                .put("active", status == PanelMcpService.Status.RUNNING || status == PanelMcpService.Status.STARTING)
                .put("status", status.label).put("url", url ?: JSONObject.NULL).toString()
        }

        @JavascriptInterface
        fun mcpAction(action: String) = runOnUiThread {
            if (!isDestroyed && !isFinishing) performMcpAction(action)
        }

        @JavascriptInterface
        fun saveMcpConfig(port: Int, lan: Boolean) = runOnUiThread {
            if (isDestroyed || isFinishing || port !in 1024..65535) return@runOnUiThread
            if (PanelMcpService.status in setOf(PanelMcpService.Status.RUNNING, PanelMcpService.Status.STARTING)) {
                notifyUser("请先停止 MCP 服务")
            } else {
                PanelMcpSettings.save(this@PanelActivity, PanelMcpSettings.Config(port, lan))
                notifyUser("MCP 设置已保存")
            }
        }

        @JavascriptInterface
        fun webState(): String {
            val config = PanelWebSettings.config(applicationContext)
            val status = PanelWebService.status
            val active = status == PanelWebService.Status.RUNNING || status == PanelWebService.Status.STARTING
            return JSONObject().put("port", config.port).put("lan", config.lan)
                .put("active", active)
                .put("status", status.name.lowercase())
                .put("status_label", status.label)
                .put("url", config.loopbackUrl())
                .put("lan_url", config.lanUrl() ?: JSONObject.NULL)
                .put("lan_ip", PanelWebSettings.Config.lanIp() ?: JSONObject.NULL)
                .toString()
        }

        @JavascriptInterface
        fun webAction(action: String) = runOnUiThread {
            if (!isDestroyed && !isFinishing) performWebAction(action)
        }

        @JavascriptInterface
        fun saveWebConfig(port: Int, lan: Boolean) = runOnUiThread {
            if (isDestroyed || isFinishing || port !in 1024..65535) return@runOnUiThread
            if (PanelWebService.status in setOf(PanelWebService.Status.RUNNING, PanelWebService.Status.STARTING)) {
                notifyUser("请先停止网页服务")
            } else {
                PanelWebSettings.save(this@PanelActivity, PanelWebSettings.Config(port, lan))
                notifyUser("网页服务设置已保存")
            }
        }

        @JavascriptInterface
        fun vibrate(durationMs: Int) {
            val ms = durationMs.coerceIn(4, 30).toLong()
            val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            val vibrator = vm?.defaultVibrator
            if (vibrator != null && vibrator.hasVibrator()) {
                val effect = VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE)
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val attrs = VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH)
                        vibrator.vibrate(effect, attrs)
                    } else {
                        vibrator.vibrate(effect)
                    }
                }
            } else {
                runOnUiThread {
                    if (!isDestroyed && !isFinishing && ::web.isInitialized) {
                        web.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                }
            }
        }
        @JavascriptInterface
        fun setCanGoBack(canGoBack: Boolean) {
            runOnUiThread {
                if (!isDestroyed && !isFinishing && ::backCallback.isInitialized) {
                    backCallback.isEnabled = canGoBack
                }
            }
        }

        @JavascriptInterface
        fun finishFromBack() {
            runOnUiThread {
                if (!isDestroyed && !isFinishing) {
                    if (::backCallback.isInitialized) backCallback.isEnabled = false
                    finish()
                }
            }
        }

        @JavascriptInterface
        fun aiState(): String = ai.state().toString()

        @JavascriptInterface
        fun aiSaveProvider(json: String): String = runCatching { ai.saveProvider(JSONObject(json)) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "保存失败") }.toString()

        @JavascriptInterface
        fun aiDeleteProvider(id: String): String = runCatching {
            ai.deleteProvider(id)
            JSONObject().put("ok", true)
        }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "删除失败") }.toString()

        @JavascriptInterface
        fun aiSetActive(id: String): String = runCatching {
            ai.setActive(id)
            JSONObject().put("ok", true)
        }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "设置失败") }.toString()

        @JavascriptInterface
        fun aiSetConsent(value: Boolean): String {
            ai.setConsent(value)
            return """{"ok":true}"""
        }

        @JavascriptInterface
        fun aiSetAutoUpdate(value: Boolean): String {
            ai.setAutoUpdate(value)
            return """{"ok":true}"""
        }

        @JavascriptInterface
        fun aiClearTranscript(): String {
            ai.clearTranscript()
            return """{"ok":true}"""
        }

        @JavascriptInterface
        fun aiEnsureSession(): String = runCatching { ai.ensureTodaySession() }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "无法开始新对话") }.toString()

        @JavascriptInterface
        fun aiNewSession(): String = runCatching { ai.newSession() }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "无法开启新对话") }.toString()

        @JavascriptInterface
        fun aiSelectSession(id: String): String = runCatching { ai.selectSession(id) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "无法打开对话") }.toString()

        @JavascriptInterface
        fun planState(): String = runCatching { ai.planState() }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "无法读取训练计划") }.toString()

        @JavascriptInterface
        fun planSetEnabled(enabled: Boolean): String = runCatching { ai.planSetEnabled(enabled) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "保存失败") }.toString()

        @JavascriptInterface
        fun planGenerate(json: String): String = runCatching { ai.planGenerate(JSONObject(json)) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "启动失败") }.toString()

        @JavascriptInterface
        fun planCheck(): String = runCatching { ai.planCheck() }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "启动失败") }.toString()

        @JavascriptInterface
        fun planSaveSettings(json: String): String = runCatching { ai.planSaveSettings(JSONObject(json)) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "保存失败") }.toString()

        @JavascriptInterface
        fun planAutoFill(): String = runCatching { ai.planAutoFill() }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "读取失败") }.toString()

        @JavascriptInterface
        fun planAutoEquipment(json: String): String = runCatching { ai.planAutoEquipment(JSONObject(json)) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "启动失败") }.toString()

        @JavascriptInterface
        fun planUpdateDay(json: String): String = runCatching { ai.planUpdateDay(JSONObject(json)) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "保存失败") }.toString()

        @JavascriptInterface
        fun planUpdateMeta(json: String): String = runCatching { ai.planUpdateMeta(JSONObject(json)) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "保存失败") }.toString()

        @JavascriptInterface
        fun aiClearInsight(): String {
            ai.clearInsight()
            return """{"ok":true}"""
        }

        @JavascriptInterface
        fun aiTest(id: String): String = runCatching { ai.testProvider(id) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "测试失败") }.toString()

        @JavascriptInterface
        fun aiListModels(id: String): String = runCatching { ai.listModels(id) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "获取失败") }.toString()

        @JavascriptInterface
        fun aiFetchModels(json: String): String = runCatching { ai.fetchModels(JSONObject(json)) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "获取失败") }.toString()

        @JavascriptInterface
        fun aiStart(json: String): String = runCatching { ai.start(JSONObject(json)) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "启动失败") }.toString()

        @JavascriptInterface
        fun aiCancel(): String {
            ai.cancel()
            return """{"ok":true}"""
        }

        @JavascriptInterface
        fun hcState(): String = hc.state().toString()

        @JavascriptInterface
        fun hcSaveConfig(json: String): String = runCatching { hc.saveConfig(JSONObject(json)) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "保存失败") }.toString()

        @JavascriptInterface
        fun hcRequestPermissions(): String = runCatching { hc.requestPermissions() }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "无法请求权限") }.toString()

        @JavascriptInterface
        fun hcWrite(mode: String): String = runCatching { hc.write(mode) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "写入失败") }.toString()

        @JavascriptInterface
        fun appUpdateState(): String = updater.state().toString()

        @JavascriptInterface
        fun appUpdateCheck(silent: Boolean): String = runCatching { updater.check(silent) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "检查更新失败") }.toString()

        @JavascriptInterface
        fun appUpdateSetAuto(enabled: Boolean): String = runCatching { updater.setAutoCheck(enabled) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "保存失败") }.toString()

        @JavascriptInterface
        fun appUpdateIgnore(tag: String): String = runCatching { updater.ignoreVersion(tag) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "保存失败") }.toString()

        @JavascriptInterface
        fun appUpdateOpenUrl(kind: String): String = runCatching { updater.openUrl(kind) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "无法打开链接") }.toString()
    }

    private fun handleLocalApi(path: String, uri: Uri): WebResourceResponse {
        val state = when (path) {
            "/api/v1/local/sync-status" -> PanelSyncManager.currentState(applicationContext)
            "/api/v1/local/sync" -> {
                val forceKey = uri.getQueryParameter("force_key") == "1"
                val trigger = when (uri.getQueryParameter("mode")) {
                    "pull" -> PanelSyncManager.SyncTrigger.PULL
                    "auto" -> PanelSyncManager.SyncTrigger.AUTO
                    else -> PanelSyncManager.SyncTrigger.MANUAL
                }
                PanelSyncManager.startSync(applicationContext, forceRecoverKey = forceKey, trigger = trigger)
            }
            "/api/v1/local/theme" -> {
                val theme = PanelThemePolicy.resolve(
                    uri.getQueryParameter("mode"),
                    legacyTheme = null,
                    systemNight = systemNightMode(),
                    explicitMode = true,
                )
                themePreference = theme.mode
                getSharedPreferences("panel_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .putString("ui_theme_mode", theme.mode)
                    .putString("ui_theme", if (theme.dark) "dark" else "light")
                    .apply()
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) {
                        applySystemBarAppearance(theme.dark)
                    }
                }
                val effectiveTheme = if (theme.dark) "dark" else "light"
                return response(
                    200,
                    "application/json",
                    """{"mode":"${theme.mode}","theme":"$effectiveTheme"}""",
                )
            }
            "/api/v1/local/haptic" -> {
                val kind = uri.getQueryParameter("kind") ?: "tick"
                runOnUiThread {
                    if (!isDestroyed && !isFinishing && ::web.isInitialized) {
                        val code = when (kind) {
                            "confirm" -> HapticFeedbackConstants.CONFIRM
                            "reject" -> HapticFeedbackConstants.REJECT
                            else -> HapticFeedbackConstants.CLOCK_TICK
                        }
                        web.performHapticFeedback(code)
                    }
                }
                return response(200, "application/json", """{"ok":true}""")
            }
            "/api/v1/local/auto-sync" -> {
                val enabled = uri.getQueryParameter("enabled") != "0"
                PanelSyncManager.setAutoSyncOnOpen(applicationContext, enabled)
            }
            "/api/v1/local/data-source" -> PanelSyncManager.setIndependent(
                applicationContext, uri.getQueryParameter("mode") != "legacy",
            )
            "/api/v1/local/open-huawei-health" -> {
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) {
                        if (!PanelSyncManager.launchHuaweiHealth(this)) {
                            notifyUser("未找到「华为运动健康」应用")
                        }
                    }
                }
                PanelSyncManager.currentState(applicationContext)
            }
            "/api/v1/local/import" -> {
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) launchManualImportPicker()
                }
                PanelSyncManager.currentState(applicationContext)
            }
            "/api/v1/local/clear-research-archive" -> {
                runOnUiThread {
                    if (!isDestroyed && !isFinishing && !inProgress) confirmResearchArchiveClear()
                }
                PanelSyncManager.currentState(applicationContext)
            }
            "/api/v1/local/clear" -> {
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) confirmAndClear()
                }
                PanelSyncManager.currentState(applicationContext)
            }
            else -> return response(404, "application/json", """{"error":"未知的本地接口"}""")
        }
        return response(200, "application/json", state.toJson())
    }

    private fun prepareEcgExport(recordId: Long, format: String, image: String) {
        val temp = try {
            File.createTempFile("ecg-export-", ".tmp", cacheDir)
        } catch (_: IOException) {
            notifyUser("无法创建心电图导出文件")
            return
        }
        pendingEcgExportFile = temp.name
        worker.execute {
            val prepared = runCatching {
                when (format) {
                    "CSV" -> {
                        val csv = api("/api/v1/dashboard/ecg.csv", "id=$recordId")
                        if (csv.getInt(0) != 200) throw IOException()
                        temp.writeText(csv.getString(3))
                    }
                    "PNG" -> temp.writeBytes(Base64.decode(image, Base64.DEFAULT))
                    "PDF" -> writeEcgPdf(temp, image)
                }
            }.isSuccess
            runOnUiThread {
                if (!prepared || isFinishing || isDestroyed) {
                    pendingEcgExportFile = null
                    temp.delete()
                    if (!prepared) notifyUser("无法生成心电图报告")
                    return@runOnUiThread
                }
                PanelSyncManager.suppressNextAutoSync()
                val mime = when (format) {
                    "CSV" -> "text/csv"
                    "PNG" -> "image/png"
                    else -> "application/pdf"
                }
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(mime).putExtra(Intent.EXTRA_TITLE, "ECG_$recordId.${format.lowercase()}")
                ecgPickerLaunched = true
                runCatching { ecgExporter.launch(intent) }.onFailure {
                    pendingEcgExportFile = null
                    ecgPickerLaunched = false
                    temp.delete()
                    notifyUser("无法打开文件选择器")
                }
            }
        }
    }

    private fun writeEcgPdf(file: File, image: String) {
        val bytes = Base64.decode(image, Base64.DEFAULT)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..6144 || bounds.outHeight !in 1..1000) throw IOException()
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: throw IOException()
        val document = PdfDocument()
        try {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { textSize = 12f }
            val pointsPerPixel = (50 * 72f / 25.4f) / bitmap.height
            val sliceWidth = (720 / pointsPerPixel).toInt()
            var left = 0
            var pageNumber = 1
            while (left < bitmap.width) {
                val right = minOf(bitmap.width, left + sliceWidth)
                val page = document.startPage(PdfDocument.PageInfo.Builder(792, 612, pageNumber++).create())
                page.canvas.drawText("ECG · Lead I · 25 mm/s · 10 mm/mV", 36f, 42f, paint)
                page.canvas.drawBitmap(bitmap, Rect(left, 0, right, bitmap.height),
                    RectF(36f, 62f, 36f + (right - left) * pointsPerPixel, 62f + bitmap.height * pointsPerPixel), paint)
                document.finishPage(page)
                left = right
            }
            file.outputStream().use(document::writeTo)
        } finally {
            document.close()
            bitmap.recycle()
        }
    }

    private fun launchPanelExport(selection: PanelExport) {
        if (pendingPanelExport != null) return
        pendingPanelExport = selection
        PanelSyncManager.suppressNextAutoSync()
        val launcher = when (selection) {
            PanelExport.KEY -> keyExporter
            PanelExport.DECRYPTED -> zipExporter
            else -> databaseExporter
        }
        launcher.launch(selection.filename())
    }

    private fun copyDatabaseKey() {
        PanelSyncManager.queueFileOperation {
            val key = runCatching { PanelExport.resolveKey(applicationContext) }.getOrNull()
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (key == null) notifyUser("无法获取密钥，请检查 Root 权限和华为运动健康是否已启动")
                else {
                    copySensitive(this, "SQLCipher 密钥", key)
                    notifyUser("密钥已复制")
                }
            }
        }
    }

    private fun performWebAction(action: String) {
        val service = Intent(this, PanelWebService::class.java)
        when (action) {
            "start" -> runCatching { startForegroundService(service) }
                .onSuccess {
                    if (Build.VERSION.SDK_INT >= 33 &&
                        checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) openNotificationPermissionPrompt("web")
                }
                .onFailure { notifyUser("无法启动网页服务") }
            "stop" -> {
                stopService(service)
                notifyUser("正在停止网页服务")
            }
        }
    }

    private fun performMcpAction(action: String) {
        val service = Intent(this, PanelMcpService::class.java)
        when (action) {
            "start" -> runCatching { startForegroundService(service) }
                .onSuccess {
                    if (Build.VERSION.SDK_INT >= 33 &&
                        checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) openNotificationPermissionPrompt("mcp")
                }
                .onFailure { notifyUser("无法启动 MCP 服务") }
            "stop" -> {
                stopService(service)
                notifyUser("正在停止 MCP 服务")
            }
            "copy-token" -> {
                copySensitive(this, "MCP Token", PanelMcpSettings.token(this))
                notifyUser("Token 已复制")
            }
            "copy-config" -> {
                val config = PanelMcpSettings.config(this)
                val host = config.host()
                if (host == null) {
                    notifyUser("当前没有可用的局域网 IPv4 地址")
                    return
                }
                val server = JSONObject().put("type", "http").put("url", "http://$host:${config.port}/mcp")
                    .put("headers", JSONObject().put("Authorization", "Bearer ${PanelMcpSettings.token(this)}"))
                val json = JSONObject().put("mcpServers", JSONObject().put("huawei-health", server))
                copySensitive(this, "MCP 客户端配置", json.toString(2))
                notifyUser("MCP 客户端配置已复制")
            }
            "reset" -> {
                stopService(service)
                PanelMcpSettings.resetToken(this)
                notifyUser("Token 已重置")
            }
        }
    }

    private fun requestWatchCallPermissionsIfNeeded(openListenerIfReady: Boolean) {
        val wanted = listOf(
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.ANSWER_PHONE_CALLS,
        )
        val missing = wanted.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            watchCallPermissions.launch(missing.toTypedArray())
            return
        }
        if (openListenerIfReady && !WatchNotificationListener.isAccessGranted(applicationContext)) {
            openWatchNotificationAccessSettings()
        }
    }

    private fun finishWatchInteropPermissionRequest() {
        if (openNotificationAccessAfterWatchPermissions) {
            openNotificationAccessAfterWatchPermissions = false
            if (WatchInteropPermissionOnboarding.notificationAccessMissing(applicationContext)) {
                openWatchNotificationAccessSettings()
            }
        }
        if (::web.isInitialized && !isDestroyed) {
            web.evaluateJavascript(
                "window.__onWatchInteropPermissionsResult?.()",
                null,
            )
        }
    }

    private fun openWatchNotificationAccessSettings() {
        runCatching {
            startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
        }
    }

    private fun showWatchNotificationPermissionPrompt() {
        openNotificationPermissionPrompt("watch")
    }

    private fun openNotificationPermissionPrompt(context: String) {
        if (::web.isInitialized && !isDestroyed) {
            web.evaluateJavascript(
                "window.__openAppNotificationPermissionPrompt?.(${JSONObject.quote(context)})",
                null,
            )
        }
    }

    private fun launchManualImportPicker() {
        if (inProgress) return
        PanelSyncManager.suppressNextAutoSync()
        picker.launch(arrayOf("*/*"))
    }

    private fun confirmAndClear() {
        AlertDialog.Builder(this)
            .setTitle("清除本地健康数据？")
            .setMessage("将删除本 App 内已同步的健康数据库和缓存密钥，原华为运动健康数据不受影响。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清除") { _, _ ->
                PanelSyncManager.clearAll(applicationContext) { state ->
                    runOnUiThread {
                        if (!isDestroyed && !isFinishing) {
                            pushSyncStateToWeb(state)
                            notifyUser(state.message ?: "已清除本地数据")
                        }
                    }
                }
            }
            .show()
    }

    private fun asset(path: String): WebResourceResponse {
        val name = if (path == "/") "index.html" else path.removePrefix("/")
        if (!name.matches(Regex("[A-Za-z0-9._/-]+")) || name.split('/').any { it == "." || it == ".." }
            || (name !in setOf("index.html", "icon.svg", "icon.png", "manifest.json") && !name.startsWith("static/"))) {
            return response(404, "text/plain", "Not found")
        }
        val mime = when (name.substringAfterLast('.')) {
            "html" -> "text/html"
            "js" -> "application/javascript"
            "css" -> "text/css"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "json" -> "application/json"
            else -> "text/plain"
        }
        return try {
            WebResourceResponse(
                mime,
                if (mime == "image/png") null else "UTF-8",
                200,
                "OK",
                NativeBackBridge.NO_CACHE_HEADERS,
                assets.open(name),
            )
        } catch (_: IOException) {
            response(404, "text/plain", "Not found")
        }
    }

    private fun inspectSource(uri: Uri) {
        if (inProgress) return
        inProgress = true
        worker.execute {
            val plain = runCatching { open(uri).use { input ->
                val header = ByteArray(16)
                if (readBlock(input, header) != header.size) throw ImportError("数据库文件不完整")
                when {
                    header[0] == 0x50.toByte() && header[1] == 0x4b.toByte() &&
                        header[2] == 3.toByte() && header[3] == 4.toByte() -> "zip"
                    DatabaseDecryptor.isPlain(header) -> "sqlite"
                    header[4] == 0.toByte() && header[5] == 8.toByte() &&
                        header[6] == 0.toByte() && header[7] == 0.toByte() &&
                        (header[8].toInt() and 255) in 21..64 &&
                        (9..15).all { header[it] == 0.toByte() } -> "watch-ecg"
                    else -> "encrypted"
                }
            } }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                inProgress = false
                plain.onSuccess { format ->
                    when (format) {
                        "zip" -> prepareResearchArchive(uri)
                        "sqlite" -> importSnapshot(uri, null)
                        "watch-ecg" -> importWatchEcg(uri)
                        else -> if (PanelSyncManager.currentState(applicationContext).independent) {
                            notifyUser("独立模式支持手表心电文件、明文数据库和研究 ZIP")
                        } else {
                            promptForKey(uri)
                        }
                    }
                }
                    .onFailure { notifyUser(it.message ?: "无法读取选中的文件") }
            }
        }
    }

    private fun importWatchEcg(uri: Uri) {
        inProgress = true
        worker.execute {
            val result = runCatching {
                val file = File.createTempFile("watch-ecg-", ".bin", cacheDir)
                try {
                    open(uri).use { input ->
                        file.outputStream().use { output ->
                            val buffer = ByteArray(8192)
                            var total = 0
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                if (total > 2 * 1024 * 1024) throw ImportError("心电文件超过 2 MB")
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                    val offset = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000
                    panelPython(applicationContext).callAttr(
                        "import_watch_ecg", file.path, database.path, offset,
                    ).toInt()
                } finally {
                    file.delete()
                }
            }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                inProgress = false
                result.onSuccess { count ->
                    val message = if (count == 0) "心电记录已存在" else "已导入 $count 条手表心电记录"
                    PanelSyncManager.notifyExternalUpdate(applicationContext, message)
                    web.loadUrl(panelHome)
                    notifyUser(message)
                }.onFailure { notifyUser("无法导入手表心电文件，请检查文件格式和完整性") }
            }
        }
    }

    private fun prepareResearchArchive(uri: Uri) {
        inProgress = true
        progressDialog = AlertDialog.Builder(this).setMessage("正在检查研究数据库…")
            .setCancelable(false).show()
        worker.execute {
            val directory = runCatching {
                java.nio.file.Files.createTempDirectory(cacheDir.toPath(), "research-zip-").toFile()
            }
            val prepared = directory.mapCatching { folder ->
                val zip = File(folder, "source.zip")
                open(uri).use { input ->
                    zip.outputStream().buffered().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > 1024L * 1024 * 1024) throw ImportError("ZIP 文件超过 1 GB")
                            output.write(buffer, 0, count)
                        }
                    }
                }
                val stage = File(folder, "prepared.sqlite")
                val offset = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000
                val result = panelPython(applicationContext).callAttr(
                    "prepare_research_archive", zip.path, stage.path, offset,
                )
                zip.delete()
                stage to JSONObject(result.toString())
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    directory.getOrNull()?.deleteRecursively()
                    return@runOnUiThread
                }
                progressDialog?.dismiss()
                progressDialog = null
                prepared.onSuccess { (stage, report) ->
                    val counts = report.getJSONObject("counts")
                    val labels = mapOf(
                        "research_heart" to "心脏健康与心电图", "research_breath" to "呼吸健康",
                        "research_sleep" to "睡眠呼吸暂停", "research_vascular" to "血管健康",
                        "research_plateau" to "高原血氧", "research_pressure" to "血压研究",
                    )
                    val message = buildString {
                        for ((metric, label) in labels) {
                            val fields = counts.optJSONObject(metric) ?: continue
                            appendLine("$label · ${fields.keys().asSequence().sumOf { fields.getInt(it) }} 条")
                        }
                        val skipped = report.optJSONArray("skipped")
                        if (skipped != null && skipped.length() > 0) {
                            appendLine("已跳过")
                            for (index in 0 until skipped.length()) appendLine(skipped.getString(index))
                        }
                    }
                    val dialog = AlertDialog.Builder(this).setTitle("导入研究记录？")
                        .setMessage(message).setNegativeButton("取消", null)
                        .setPositiveButton("导入", null).create()
                    var commit = false
                    dialog.setOnShowListener {
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                            commit = true
                            dialog.dismiss()
                            commitResearchArchive(stage)
                        }
                    }
                    dialog.setOnDismissListener {
                        if (!commit) {
                            stage.parentFile?.deleteRecursively()
                            inProgress = false
                        }
                    }
                    dialog.show()
                }.onFailure {
                    directory.getOrNull()?.deleteRecursively()
                    inProgress = false
                    android.util.Log.w("PanelImport", "Research archive validation failed", it)
                    notifyUser("无法导入研究 ZIP，请检查文件是否完整且包含已解密的研究记录")
                }
            }
        }
    }

    private fun commitResearchArchive(stage: File) {
        progressDialog = AlertDialog.Builder(this).setMessage("正在合入研究记录…")
            .setCancelable(false).show()
        worker.execute {
            val result = runCatching {
                panelPython(applicationContext).callAttr("commit_research_archive", database.path, stage.path)
            }
            stage.parentFile?.deleteRecursively()
            finishResearchArchiveChange(result, "已导入研究记录")
        }
    }

    private fun confirmResearchArchiveClear() {
        AlertDialog.Builder(this).setTitle("清除已导入的研究记录？")
            .setMessage("将清除从已解密 ZIP 导入的研究记录和心电图。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清除") { _, _ ->
                if (inProgress) return@setPositiveButton
                inProgress = true
                worker.execute {
                    val result = runCatching {
                        panelPython(applicationContext).callAttr("clear_research_archive", database.path)
                    }
                    finishResearchArchiveChange(result, "已清除导入的研究记录")
                }
            }.show()
    }

    private fun finishResearchArchiveChange(result: Result<*>, message: String) {
        if (result.isSuccess) PanelSyncManager.notifyExternalUpdate(applicationContext, message)
        runOnUiThread {
            if (isDestroyed || isFinishing) return@runOnUiThread
            inProgress = false
            progressDialog?.dismiss()
            progressDialog = null
            result.onFailure { android.util.Log.w("PanelImport", "Research archive update failed", it) }
            notifyUser(if (result.isSuccess) message else "无法更新导入的研究记录")
        }
    }

    private fun promptForKey(uri: Uri) {
        val input = EditText(this).apply {
            hint = "64 位十六进制密钥"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val field = FrameLayout(this).apply {
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, 0, pad, 0)
            addView(input, FrameLayout.LayoutParams(-1, -2))
        }
        val dialog = AlertDialog.Builder(this).setTitle("输入数据库密钥").setView(field)
            .setNegativeButton("取消", null).setPositiveButton("导入", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    val key = DatabaseDecryptor.rawKey(input.text.toString())
                    input.text.clear()
                    dialog.dismiss()
                    importSnapshot(uri, key)
                } catch (error: IllegalArgumentException) {
                    input.error = error.message
                }
            }
        }
        dialog.show()
    }

    private fun importSnapshot(uri: Uri, key: ByteArray?) {
        if (inProgress) { key?.fill(0); return }
        inProgress = true
        progressDialog = AlertDialog.Builder(this).setMessage("正在导入本地健康数据…")
            .setCancelable(false).show()
        worker.execute {
            val result = runCatching {
                val inputFile = File.createTempFile("health-import-", ".sqlite", cacheDir)
                try {
                    val totalBytes = contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                        afd.length.takeIf { it > 0L }
                    } ?: -1L
                    BufferedInputStream(open(uri)).use { source ->
                        inputFile.outputStream().buffered().use { target ->
                            if (key == null) source.copyTo(target)
                            else DatabaseDecryptor.decrypt(source, target, key, totalBytes)
                        }
                    }
                    PanelSyncManager.normalizeSqliteHeader(inputFile)
                    PanelSyncManager.clearSourceDbSignature(applicationContext)
                    val offsetMinutes = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000
                    panelPython(applicationContext).callAttr(
                        "import_snapshot",
                        inputFile.path,
                        database.path,
                        offsetMinutes,
                        "手动导入",
                        "",
                        false,
                    )
                } finally {
                    inputFile.delete()
                }
            }
            key?.fill(0)
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                progressDialog?.dismiss()
                progressDialog = null
                inProgress = false
                result.onSuccess {
                    PanelSyncManager.notifyExternalUpdate(applicationContext, "已导入本地健康数据库")
                    if (::backCallback.isInitialized) backCallback.isEnabled = false
                    web.loadUrl(panelHome)
                    notifyUser("已更新离线面板")
                }.onFailure {
                    notifyUser(if (it is ImportError) it.message.orEmpty() else "无法导入，请确认文件是完整的数据库快照")
                }
            }
        }
    }

    private fun exportRoute(uri: Uri) {
        if (pendingExport != null) return
        worker.execute {
            val result = runCatching { api(uri.path.orEmpty(), uri.encodedQuery.orEmpty()) }.getOrNull()
            runOnUiThread {
                if (isDestroyed || isFinishing || pendingExport != null) return@runOnUiThread
                if (result == null || result.getInt(0) != 200) notifyUser("这条训练暂无可导出的路线")
                else {
                    pendingExport = uri.encodedQuery.orEmpty()
                    exporter.launch(result.getString(2).takeIf { it.endsWith(".gpx") } ?: "route.gpx")
                }
            }
        }
    }

    private fun open(uri: Uri): InputStream =
        contentResolver.openInputStream(uri) ?: throw ImportError("无法打开数据库文件")

    private fun api(path: String, query: String) =
        JSONArray(panelPython(applicationContext).callAttr("request", database.path, path, query).toString())

    private fun notifyUser(message: String) = runOnUiThread {
        if (!isDestroyed && !isFinishing) {
            Toast.makeText(
                this,
                message.replace("手表", "设备"),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    @Suppress("DEPRECATION")
    private fun currentAppVersionCode(): Long =
        runCatching { packageManager.getPackageInfo(packageName, 0).longVersionCode }.getOrDefault(-1L)

    private fun clearCacheIfAppUpgraded(target: WebView) {
        val prefs = getSharedPreferences("panel_prefs", Context.MODE_PRIVATE)
        val currentVersion = currentAppVersionCode()
        if (currentVersion > 0L && prefs.getLong("last_asset_version", -1L) != currentVersion) {
            target.clearCache(true)
            prefs.edit().putLong("last_asset_version", currentVersion).apply()
        }
    }
}

internal object MapTilePolicy {
    private val autonaviHost = Regex("""web(?:rd|st)0[1-4]\.is\.autonavi\.com""")

    fun isAllowed(scheme: String?, host: String?, port: Int = -1): Boolean {
        if (!scheme.equals("https", ignoreCase = true)) return false
        if (port != -1 && port != 443) return false
        val normalized = host?.lowercase() ?: return false
        return autonaviHost.matches(normalized)
    }
}

internal object NativeBackBridge {
    const val BACK_PRESS_JS = "window.__onNativeBackPress && window.__onNativeBackPress()"
    const val SYNC_STATE_JS = "window.__syncNativeBackState && window.__syncNativeBackState(true)"
    val NO_CACHE_HEADERS = mapOf(
        "Cache-Control" to "no-store, no-cache, must-revalidate",
        "Pragma" to "no-cache",
    )
}

private fun Uri.localPanel(): Boolean = scheme == "https" && host == panelHost && (port == -1 || port == 443)

private fun Uri.allowedMapTile(): Boolean = MapTilePolicy.isAllowed(scheme, host, port)

private fun response(code: Int, mime: String, body: String): WebResourceResponse {
    val reason = when (code) {
        200 -> "OK"
        400 -> "Bad Request"
        403 -> "Forbidden"
        404 -> "Not Found"
        else -> "Internal Server Error"
    }
    return WebResourceResponse(
        mime,
        "UTF-8",
        code,
        reason,
        NativeBackBridge.NO_CACHE_HEADERS,
        body.byteInputStream(Charsets.UTF_8),
    )
}
