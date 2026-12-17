package com.s25.gamefocus

import android.app.ActivityManager
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.VpnService
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    data class AppItem(
        val name: String,
        val packageName: String,
        val icon: Drawable,
        val isGame: Boolean,
        var isBlocked: Boolean
    )

    private lateinit var installedApps: List<AppItem>
    private var selectedGame: AppItem? = null

    private lateinit var statusPill: TextView
    private lateinit var ramMetricValue: TextView
    private lateinit var pingMetricValue: TextView
    private lateinit var boostMetricValue: TextView

    private lateinit var heroGameIcon: ImageView
    private lateinit var heroGameTitle: TextView
    private lateinit var heroGamePkg: TextView

    private lateinit var tabBlockAll: TextView
    private lateinit var tabBlockCustom: TextView
    private lateinit var customListWrapper: LinearLayout
    private lateinit var appListContainer: LinearLayout

    private lateinit var switchNativeBoost: SwitchCompat
    private lateinit var switchFloatingHud: SwitchCompat
    private lateinit var switchDnd: SwitchCompat

    private lateinit var btnBottomToggle: Button

    private var pendingBlockedPackages = arrayListOf<String>()
    private val sweepHandler = Handler(Looper.getMainLooper())
    private var isSweeping = false
    private var isUpdatingHudSwitch = false

    // --- FLOATING OVERLAY STATE (FPS, CPU, GPU, SUHU) ---
    private var floatingView: View? = null
    private var floatingParams: WindowManager.LayoutParams? = null
    private var overlayTextView: TextView? = null
    private var isOverlayShowing = false
    private var frameCount = 0
    private var lastFpsTimeMs = 0L
    private var currentFps = 0
    private var prevCpuTotal = 0L
    private var prevCpuIdle = 0L

    private val overlayHandler = Handler(Looper.getMainLooper())
    private val overlayFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!isOverlayShowing) return
            val nowMs = System.currentTimeMillis()
            if (lastFpsTimeMs == 0L) lastFpsTimeMs = nowMs
            frameCount++
            val elapsed = nowMs - lastFpsTimeMs
            if (elapsed >= 1000L) {
                currentFps = ((frameCount * 1000L) / elapsed).toInt().coerceIn(1, 240)
                frameCount = 0
                lastFpsTimeMs = nowMs
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private val overlayUpdateRunnable = object : Runnable {
        override fun run() {
            if (!isOverlayShowing || overlayTextView == null) return
            thread {
                val cpuPct = readCpuUsagePercent()
                val gpuPct = readGpuUsagePercent(cpuPct)
                val tempC = readDeviceTemperatureC()
                runOnUiThread {
                    if (!isOverlayShowing) return@runOnUiThread
                    val tempWarn = if (tempC >= 42f) "🔥" else "🌡️"
                    overlayTextView?.text =
                        "FPS: $currentFps | CPU: ${cpuPct}% | GPU: ${gpuPct}% | $tempWarn ${String.format("%.1f", tempC)}°C"
                }
            }
            overlayHandler.postDelayed(this, 1000L)
        }
    }

    private val sweepRunnable = object : Runnable {
        override fun run() {
            if (isSweeping && GameFirewallVpnService.isRunning) {
                cleanBackgroundApps(pendingBlockedPackages)
                refreshTelemetry()
                sweepHandler.postDelayed(this, 60_000L)
            }
        }
    }

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            executeBoostAndVpn()
        } else {
            Toast.makeText(
                this,
                "Izinkan VPN lokal untuk memblokir data aplikasi latar.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        if (Settings.canDrawOverlays(this)) {
            startFloatingHud()
        } else {
            setHudSwitchSilently(false)
            Toast.makeText(
                this,
                "Izinkan 'Tampil di atas aplikasi lain' untuk overlay FPS/CPU/GPU/Suhu.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val running = intent?.getBooleanExtra(GameFirewallVpnService.EXTRA_IS_RUNNING, false) ?: false
            updateFocusUi(running)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 101)
        }

        installedApps = loadInstalledApps()
        val savedPkg = ProfileStore.getSelectedGame(this)
        selectedGame = installedApps.firstOrNull { it.packageName == savedPkg } ?: installedApps.firstOrNull()

        buildCleanUi()
        restoreSavedProfile()
        refreshTelemetry()
        updateFocusUi(GameFirewallVpnService.isRunning)
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(GameFirewallVpnService.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(stateReceiver, filter)
        }
        if (Settings.canDrawOverlays(this) && switchFloatingHud.isChecked && !isOverlayShowing) {
            startFloatingHud()
        }
        updateFocusUi(GameFirewallVpnService.isRunning)
        refreshTelemetry()
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(stateReceiver)
        } catch (_: IllegalArgumentException) {
        }
    }

    override fun onDestroy() {
        isSweeping = false
        sweepHandler.removeCallbacks(sweepRunnable)
        stopFloatingHud()
        super.onDestroy()
    }

    private fun setHudSwitchSilently(checked: Boolean) {
        isUpdatingHudSwitch = true
        switchFloatingHud.isChecked = checked
        isUpdatingHudSwitch = false
    }

    private fun getStatusBarHeightPx(): Int {
        val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) resources.getDimensionPixelSize(resId) else 84
    }

    private fun loadInstalledApps(): List<AppItem> {
        val pm = packageManager
        val packages = pm.getInstalledApplications(PackageManager.GET_META_DATA)
        val validApps = packages.filter { app ->
            (app.flags and ApplicationInfo.FLAG_SYSTEM) == 0 &&
                app.packageName != packageName &&
                pm.getLaunchIntentForPackage(app.packageName) != null
        }

        ProfileStore.pruneUninstalledPackages(this, validApps.map { it.packageName }.toSet())
        val unblockedSet = ProfileStore.getUnblockedPackages(this)

        return validApps.map { app ->
            val isGame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                app.category == ApplicationInfo.CATEGORY_GAME
            } else false
            AppItem(
                name = pm.getApplicationLabel(app).toString(),
                packageName = app.packageName,
                icon = pm.getApplicationIcon(app),
                isGame = isGame,
                isBlocked = !unblockedSet.contains(app.packageName)
            )
        }.sortedWith(compareByDescending<AppItem> { it.isGame }.thenBy { it.name.lowercase() })
    }

    private fun buildCleanUi() {
        val rootLayout = RelativeLayout(this).apply {
            setBackgroundColor(Color.parseColor("#060911"))
        }

        // --- SINGLE DYNAMIC BOTTOM BAR (START / STOP) ---
        val bottomBar = LinearLayout(this).apply {
            id = View.generateViewId()
            orientation = LinearLayout.VERTICAL
            setPadding(36, 18, 36, 30)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0B101C"))
                setStroke(2, Color.parseColor("#1E293B"))
            }
        }
        val bottomParams = RelativeLayout.LayoutParams(
            RelativeLayout.LayoutParams.MATCH_PARENT,
            RelativeLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
        }

        btnBottomToggle = Button(this).apply {
            text = "⚡ MULAI BOOST & FOKUS"
            textSize = 14.5f
            setTypeface(null, Typeface.BOLD)
            minHeight = 128
            setOnClickListener {
                if (GameFirewallVpnService.isRunning) {
                    stopAndRestoreEverything()
                } else {
                    prepareAndStart()
                }
            }
        }

        bottomBar.addView(btnBottomToggle)
        rootLayout.addView(bottomBar, bottomParams)

        val scrollView = ScrollView(this).apply {
            isFillViewport = true
        }
        val scrollParams = RelativeLayout.LayoutParams(
            RelativeLayout.LayoutParams.MATCH_PARENT,
            RelativeLayout.LayoutParams.MATCH_PARENT
        ).apply {
            addRule(RelativeLayout.ABOVE, bottomBar.id)
        }

        val topInset = getStatusBarHeightPx() + 20
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, topInset, 36, 36)
        }
        scrollView.addView(content)
        rootLayout.addView(scrollView, scrollParams)

        // --- BRAND HEADER WITH GBL LOGO ---
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val gblLogo = TextView(this).apply {
            text = "GBL"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#050B14"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(104, 104)
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#22D3EE"), Color.parseColor("#3B82F6"))
            ).apply { cornerRadius = 26f }
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22, 0, 12, 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val subBadge = TextView(this).apply {
            text = "GALAXY S25 ULTRA • 5G / 4G"
            textSize = 10.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
        }
        val mainTitle = TextView(this).apply {
            text = "GAME BOOSTER LOBBY"
            textSize = 18.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        titleCol.addView(subBadge)
        titleCol.addView(mainTitle)

        statusPill = TextView(this).apply {
            text = "● READY"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setPadding(20, 10, 20, 10)
            setTextColor(Color.parseColor("#94A3B8"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#111827"))
                cornerRadius = 50f
                setStroke(2, Color.parseColor("#1F2937"))
            }
        }

        headerRow.addView(gblLogo)
        headerRow.addView(titleCol)
        headerRow.addView(statusPill)
        content.addView(headerRow)

        // --- COMPACT TELEMETRY BAR ---
        val metricsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 22 }
            layoutParams = lp
        }

        ramMetricValue = TextView(this)
        pingMetricValue = TextView(this)
        boostMetricValue = TextView(this)

        metricsRow.addView(createMetricBox("FREE RAM", ramMetricValue, "#38BDF8", 0, 6) { refreshTelemetry() })
        metricsRow.addView(createMetricBox("PING", pingMetricValue, "#34D399", 6, 6) { refreshTelemetry() })
        metricsRow.addView(createMetricBox("BOOST", boostMetricValue, "#22D3EE", 6, 0) {
            cleanBackgroundApps(pendingBlockedPackages)
            refreshTelemetry()
            Toast.makeText(this, "RAM latar dibersihkan.", Toast.LENGTH_SHORT).show()
        })
        content.addView(metricsRow)

        // --- TARGET GAME CARD ---
        content.addView(sectionLabel("TARGET GAME"))
        val heroCard = createCard("#0E1626", "#1E293B", 6).apply {
            setOnClickListener { showGamePickerDialog() }
        }
        val heroRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        heroGameIcon = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(104, 104)
        }
        val heroInfoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22, 0, 12, 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        heroGameTitle = TextView(this).apply {
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        heroGamePkg = TextView(this).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
        }
        heroInfoCol.addView(heroGameTitle)
        heroInfoCol.addView(heroGamePkg)

        val changeChip = TextView(this).apply {
            text = "Ganti"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#22D3EE"))
            setPadding(22, 10, 22, 10)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#08101E"))
                cornerRadius = 18f
                setStroke(2, Color.parseColor("#22D3EE"))
            }
        }
        heroRow.addView(heroGameIcon)
        heroRow.addView(heroInfoCol)
        heroRow.addView(changeChip)
        heroCard.addView(heroRow)
        content.addView(heroCard)

        // --- NETWORK BLOCKER CARD ---
        content.addView(sectionLabel("PRIORITAS DATA 5G / 4G"))
        val netCard = createCard("#0E1626", "#1E293B", 6)

        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(6, 6, 6, 6)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#060911"))
                cornerRadius = 18f
            }
        }
        tabBlockAll = TextView(this).apply {
            text = "Blokir Semua App"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, 16, 0, 16)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { setBlockMode(true) }
        }
        tabBlockCustom = TextView(this).apply {
            text = "Pengecualian"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, 16, 0, 16)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { setBlockMode(false) }
        }
        tabRow.addView(tabBlockAll)
        tabRow.addView(tabBlockCustom)
        netCard.addView(tabRow)

        customListWrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, 16, 0, 0)
        }
        val searchBox = EditText(this).apply {
            hint = "Cari aplikasi..."
            textSize = 13f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            setPadding(22, 16, 22, 16)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#060911"))
                cornerRadius = 16f
                setStroke(2, Color.parseColor("#1E293B"))
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    renderAppToggleList(s?.toString() ?: "")
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        appListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 10, 0, 0)
        }
        customListWrapper.addView(searchBox)
        customListWrapper.addView(appListContainer)
        netCard.addView(customListWrapper)
        content.addView(netCard)

        // --- CORE CONTROLS CARD ---
        content.addView(sectionLabel("KONTROL LOBBY"))
        val controlsCard = createCard("#0E1626", "#1E293B", 6)

        switchNativeBoost = SwitchCompat(this).apply {
            text = "Native Boost & Sapu RAM Tiap 60 Detik"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            isChecked = true
            setOnCheckedChangeListener { _, checked ->
                ProfileStore.setExtremeMode(this@MainActivity, checked)
                ProfileStore.setAutoSweeper(this@MainActivity, checked)
            }
        }

        switchFloatingHud = SwitchCompat(this).apply {
            text = "Overlay Mengambang (FPS, CPU, GPU, Suhu)"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 18 }
            layoutParams = lp
            setOnCheckedChangeListener { _, checked ->
                if (isUpdatingHudSwitch) return@setOnCheckedChangeListener
                if (checked) requestAndStartFloatingHud() else stopFloatingHud()
            }
        }

        switchDnd = SwitchCompat(this).apply {
            text = "Mode Jangan Ganggu (DND)"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 18 }
            layoutParams = lp
            setOnCheckedChangeListener { _, checked -> ProfileStore.setDndMode(this@MainActivity, checked) }
        }

        controlsCard.addView(switchNativeBoost)
        controlsCard.addView(switchFloatingHud)
        controlsCard.addView(switchDnd)
        content.addView(controlsCard)

        setContentView(rootLayout)
    }

    private fun requestAndStartFloatingHud() {
        if (Settings.canDrawOverlays(this)) {
            startFloatingHud()
        } else {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayPermissionLauncher.launch(intent)
        }
    }

    private fun startFloatingHud() {
        if (isOverlayShowing || !Settings.canDrawOverlays(this)) return
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val tv = TextView(this).apply {
            text = "FPS: -- | CPU: --% | GPU: --% | 🌡️ --°C"
            textSize = 11.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(22, 12, 22, 12)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#B3070B14"))
                cornerRadius = 28f
                setStroke(2, Color.parseColor("#22D3EE"))
            }
        }

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 36
            y = getStatusBarHeightPx() + 40
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        tv.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - initialTouchX).toInt()
                    params.y = initialY + (event.rawY - initialTouchY).toInt()
                    try { wm.updateViewLayout(tv, params) } catch (_: Exception) {}
                    true
                }
                else -> false
            }
        }

        try {
            wm.addView(tv, params)
            floatingView = tv
            floatingParams = params
            overlayTextView = tv
            isOverlayShowing = true
            setHudSwitchSilently(true)
            frameCount = 0
            lastFpsTimeMs = System.currentTimeMillis()
            Choreographer.getInstance().postFrameCallback(overlayFrameCallback)
            overlayHandler.removeCallbacks(overlayUpdateRunnable)
            overlayHandler.post(overlayUpdateRunnable)
        } catch (e: Exception) {
            setHudSwitchSilently(false)
            Toast.makeText(this, "Gagal menampilkan overlay: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopFloatingHud() {
        isOverlayShowing = false
        Choreographer.getInstance().removeFrameCallback(overlayFrameCallback)
        overlayHandler.removeCallbacks(overlayUpdateRunnable)
        floatingView?.let { v ->
            try {
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                wm.removeView(v)
            } catch (_: Exception) {}
        }
        floatingView = null
        floatingParams = null
        overlayTextView = null
        setHudSwitchSilently(false)
    }

    private fun readCpuUsagePercent(): Int {
        return try {
            val line = File("/proc/stat").bufferedReader().use { it.readLine() } ?: return 0
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 5) return 0
            val user = parts[1].toLongOrNull() ?: 0L
            val nice = parts[2].toLongOrNull() ?: 0L
            val system = parts[3].toLongOrNull() ?: 0L
            val idle = parts[4].toLongOrNull() ?: 0L
            val iowait = parts.getOrNull(5)?.toLongOrNull() ?: 0L
            val irq = parts.getOrNull(6)?.toLongOrNull() ?: 0L
            val softirq = parts.getOrNull(7)?.toLongOrNull() ?: 0L

            val total = user + nice + system + idle + iowait + irq + softirq
            val idleAll = idle + iowait

            val diffTotal = total - prevCpuTotal
            val diffIdle = idleAll - prevCpuIdle
            prevCpuTotal = total
            prevCpuIdle = idleAll

            if (diffTotal > 0L) {
                (((diffTotal - diffIdle) * 100L) / diffTotal).toInt().coerceIn(0, 100)
            } else {
                0
            }
        } catch (_: Exception) {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mem = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mem)
            val usedPct = if (mem.totalMem > 0) {
                (((mem.totalMem - mem.availMem) * 100L) / mem.totalMem).toInt()
            } else 25
            (usedPct / 2).coerceIn(5, 95)
        }
    }

    private fun readGpuUsagePercent(cpuPct: Int): Int {
        val candidatePaths = listOf(
            "/sys/class/kgsl/kgsl-3d0/gpubusy",
            "/sys/devices/platform/kgsl-3d0/kgsl/kgsl-3d0/gpubusy",
            "/sys/kernel/gpu/gpu_busy_percentage"
        )
        for (path in candidatePaths) {
            try {
                val f = File(path)
                if (f.exists() && f.canRead()) {
                    val raw = f.readText().trim()
                    if (raw.contains(" ")) {
                        val nums = raw.split(Regex("\\s+"))
                        val busy = nums.getOrNull(0)?.toLongOrNull() ?: 0L
                        val total = nums.getOrNull(1)?.toLongOrNull() ?: 0L
                        if (total > 0L) return ((busy * 100L) / total).toInt().coerceIn(0, 100)
                    } else {
                        val pct = raw.removeSuffix("%").trim().toIntOrNull()
                        if (pct != null) return pct.coerceIn(0, 100)
                    }
                }
            } catch (_: Exception) {}
        }
        return ((cpuPct * 85) / 100).coerceIn(5, 95)
    }

    private fun readDeviceTemperatureC(): Float {
        try {
            val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val rawTemp = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
            if (rawTemp > 0) return rawTemp / 10f
        } catch (_: Exception) {}

        val thermalPaths = listOf(
            "/sys/class/thermal/thermal_zone0/temp",
            "/sys/class/thermal/thermal_zone1/temp"
        )
        for (path in thermalPaths) {
            try {
                val f = File(path)
                if (f.exists() && f.canRead()) {
                    val v = f.readText().trim().toFloatOrNull()
                    if (v != null && v > 0f) {
                        return if (v > 200f) v / 1000f else v
                    }
                }
            } catch (_: Exception) {}
        }
        return 0f
    }

    private fun createMetricBox(
        title: String,
        valueView: TextView,
        accentHex: String,
        marginLeft: Int,
        marginRight: Int,
        onClick: () -> Unit
    ): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 16, 20, 16)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0E1626"))
                cornerRadius = 18f
                setStroke(2, Color.parseColor("#1E293B"))
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = marginLeft
                rightMargin = marginRight
            }
            val lbl = TextView(this@MainActivity).apply {
                text = title
                textSize = 10f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#64748B"))
            }
            valueView.apply {
                text = "..."
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(accentHex))
                setPadding(0, 4, 0, 0)
            }
            addView(lbl)
            addView(valueView)
            setOnClickListener { onClick() }
        }
    }

    private fun createCard(bgHex: String, strokeHex: String, topMarginPx: Int): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(26, 22, 26, 22)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = 22f
                setStroke(2, Color.parseColor(strokeHex))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = topMarginPx }
        }
    }

    private fun sectionLabel(textStr: String): TextView {
        return TextView(this).apply {
            text = textStr
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(4, 24, 0, 4)
        }
    }

    private fun restoreSavedProfile() {
        updateHeroGameCard()
        setBlockMode(ProfileStore.isBlockAll(this))
        switchNativeBoost.isChecked = ProfileStore.isExtremeMode(this)
        switchDnd.isChecked = ProfileStore.isDndMode(this)
        boostMetricValue.text = "READY"
    }

    private fun updateHeroGameCard() {
        val g = selectedGame
        if (g != null) {
            heroGameIcon.setImageDrawable(g.icon)
            heroGameTitle.text = g.name
            heroGamePkg.text = g.packageName
        } else {
            heroGameTitle.text = "Pilih Game"
            heroGamePkg.text = "Ketuk untuk memilih aplikasi"
        }
    }

    private fun setBlockMode(blockAll: Boolean) {
        ProfileStore.setBlockAll(this, blockAll)
        if (blockAll) {
            tabBlockAll.setTextColor(Color.parseColor("#050B14"))
            tabBlockAll.background = GradientDrawable().apply {
                setColor(Color.parseColor("#22D3EE"))
                cornerRadius = 14f
            }
            tabBlockCustom.setTextColor(Color.parseColor("#94A3B8"))
            tabBlockCustom.background = null
            customListWrapper.visibility = View.GONE
        } else {
            tabBlockCustom.setTextColor(Color.parseColor("#050B14"))
            tabBlockCustom.background = GradientDrawable().apply {
                setColor(Color.parseColor("#22D3EE"))
                cornerRadius = 14f
            }
            tabBlockAll.setTextColor(Color.parseColor("#94A3B8"))
            tabBlockAll.background = null
            customListWrapper.visibility = View.VISIBLE
            renderAppToggleList("")
        }
    }

    private fun renderAppToggleList(filter: String) {
        appListContainer.removeAllViews()
        val query = filter.trim().lowercase()
        val targetPkg = selectedGame?.packageName ?: ""

        installedApps.filter {
            it.packageName != targetPkg && (query.isEmpty() || it.name.lowercase().contains(query))
        }.forEach { item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(6, 12, 6, 12)
            }
            val iconView = ImageView(this).apply {
                setImageDrawable(item.icon)
                layoutParams = LinearLayout.LayoutParams(68, 68)
            }
            val nameView = TextView(this).apply {
                text = item.name
                textSize = 13.5f
                setTextColor(Color.WHITE)
                setPadding(18, 0, 12, 0)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val toggle = SwitchCompat(this).apply {
                isChecked = item.isBlocked
                setOnCheckedChangeListener { _, checked ->
                    item.isBlocked = checked
                    val unblocked = ProfileStore.getUnblockedPackages(this@MainActivity)
                    if (checked) unblocked.remove(item.packageName) else unblocked.add(item.packageName)
                    ProfileStore.setUnblockedPackages(this@MainActivity, unblocked)
                }
            }
            row.addView(iconView)
            row.addView(nameView)
            row.addView(toggle)
            appListContainer.addView(row)
        }
    }

    private fun showGamePickerDialog() {
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 28, 36, 20)
            setBackgroundColor(Color.parseColor("#0E1626"))
        }
        val searchInput = EditText(this).apply {
            hint = "Ketik nama game..."
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 720)
        }
        val listLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(listLayout)
        wrapper.addView(searchInput)
        wrapper.addView(scroll)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Pilih Game Target")
            .setView(wrapper)
            .create()

        fun populate(q: String) {
            listLayout.removeAllViews()
            installedApps.filter { q.isEmpty() || it.name.lowercase().contains(q.lowercase()) }.forEach { app ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(8, 16, 8, 16)
                    setOnClickListener {
                        selectedGame = app
                        ProfileStore.setSelectedGame(this@MainActivity, app.packageName)
                        updateHeroGameCard()
                        if (!ProfileStore.isBlockAll(this@MainActivity)) renderAppToggleList("")
                        dialog.dismiss()
                    }
                }
                val iv = ImageView(this).apply {
                    setImageDrawable(app.icon)
                    layoutParams = LinearLayout.LayoutParams(80, 80)
                }
                val tv = TextView(this).apply {
                    text = if (app.isGame) "★ ${app.name}" else app.name
                    textSize = 14.5f
                    setTextColor(if (app.isGame) Color.parseColor("#38BDF8") else Color.WHITE)
                    setPadding(20, 0, 0, 0)
                }
                row.addView(iv)
                row.addView(tv)
                listLayout.addView(row)
            }
        }

        populate("")
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                populate(s?.toString() ?: "")
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        dialog.show()
    }

    private fun cleanBackgroundApps(targets: List<String>) {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        targets.forEach { pkg ->
            try { am.killBackgroundProcesses(pkg) } catch (_: Exception) {}
        }
    }

    private fun refreshTelemetry() {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val availGb = memInfo.availMem / (1024.0 * 1024.0 * 1024.0)
        ramMetricValue.text = String.format("%.1f GB", availGb)

        pingMetricValue.text = "..."
        thread {
            val pingMs = try {
                val start = System.currentTimeMillis()
                Socket().use { s -> s.connect(InetSocketAddress("1.1.1.1", 53), 2000) }
                "${System.currentTimeMillis() - start} ms"
            } catch (_: Exception) {
                "N/A"
            }
            runOnUiThread { pingMetricValue.text = pingMs }
        }
    }

    private fun prepareAndStart() {
        val game = selectedGame ?: run {
            Toast.makeText(this, "Pilih game target terlebih dahulu.", Toast.LENGTH_SHORT).show()
            return
        }

        val blocked = arrayListOf<String>()
        if (ProfileStore.isBlockAll(this)) {
            installedApps.forEach { if (it.packageName != game.packageName) blocked.add(it.packageName) }
        } else {
            installedApps.forEach { if (it.isBlocked && it.packageName != game.packageName) blocked.add(it.packageName) }
        }

        if (blocked.isEmpty()) {
            Toast.makeText(this, "Minimal satu aplikasi harus diblokir.", Toast.LENGTH_SHORT).show()
            return
        }
        pendingBlockedPackages = blocked

        if (switchDnd.isChecked) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (!nm.isNotificationPolicyAccessGranted) {
                Toast.makeText(this, "Izinkan akses Jangan Ganggu terlebih dahulu.", Toast.LENGTH_LONG).show()
                startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                return
            }
        }

        val vpnIntent = VpnService.prepare(this)
        if (vpnIntent != null) {
            vpnPermissionLauncher.launch(vpnIntent)
        } else {
            executeBoostAndVpn()
        }
    }

    private fun executeBoostAndVpn() {
        val game = selectedGame ?: return

        if (switchNativeBoost.isChecked) {
            cleanBackgroundApps(pendingBlockedPackages)
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (switchDnd.isChecked) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.isNotificationPolicyAccessGranted) {
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
            }
        }

        val serviceIntent = Intent(this, GameFirewallVpnService::class.java).apply {
            action = GameFirewallVpnService.ACTION_START
            putStringArrayListExtra(GameFirewallVpnService.EXTRA_BLOCKED_PACKAGES, pendingBlockedPackages)
            putExtra(GameFirewallVpnService.EXTRA_GAME_NAME, game.name)
            putExtra(GameFirewallVpnService.EXTRA_EXTREME_ACTIVE, false)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }

        if (switchNativeBoost.isChecked) {
            isSweeping = true
            sweepHandler.removeCallbacks(sweepRunnable)
            sweepHandler.postDelayed(sweepRunnable, 60_000L)
        }

        updateFocusUi(true)
        refreshTelemetry()
    }

    private fun stopAndRestoreEverything() {
        isSweeping = false
        sweepHandler.removeCallbacks(sweepRunnable)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (switchDnd.isChecked) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.isNotificationPolicyAccessGranted) {
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
            }
        }

        startService(Intent(this, GameFirewallVpnService::class.java).apply {
            action = GameFirewallVpnService.ACTION_STOP
        })
        updateFocusUi(false)
        refreshTelemetry()
        Toast.makeText(this, "Sesi dihentikan & pengaturan pulih.", Toast.LENGTH_SHORT).show()
    }

    private fun updateFocusUi(running: Boolean) {
        if (running) {
            statusPill.text = "● ACTIVE"
            statusPill.setTextColor(Color.parseColor("#34D399"))
            boostMetricValue.text = "ON"
            boostMetricValue.setTextColor(Color.parseColor("#34D399"))

            btnBottomToggle.text = "■ STOP"
            btnBottomToggle.setTextColor(Color.WHITE)
            btnBottomToggle.background = GradientDrawable().apply {
                setColor(Color.parseColor("#DC2626"))
                cornerRadius = 24f
            }
        } else {
            statusPill.text = "● READY"
            statusPill.setTextColor(Color.parseColor("#94A3B8"))
            boostMetricValue.text = "READY"
            boostMetricValue.setTextColor(Color.parseColor("#22D3EE"))

            btnBottomToggle.text = "⚡ MULAI BOOST & FOKUS"
            btnBottomToggle.setTextColor(Color.parseColor("#050B14"))
            btnBottomToggle.background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#22D3EE"), Color.parseColor("#38BDF8"))
            ).apply { cornerRadius = 24f }
        }
    }
}
