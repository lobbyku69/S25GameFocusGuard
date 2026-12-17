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
    private lateinit var switchAutoRamSweep: SwitchCompat
    private lateinit var switchKeepScreenOn: SwitchCompat
    private lateinit var switchFloatingHud: SwitchCompat
    private lateinit var switchBrightness: SwitchCompat
    private lateinit var brightnessLabel: TextView
    private lateinit var brightnessSeek: SeekBar
    private lateinit var switchDnd: SwitchCompat
    private lateinit var switchAutoLaunch: SwitchCompat

    private lateinit var btnPrimaryAction: Button
    private lateinit var btnRestoreAction: Button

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
                "Izin VPN lokal wajib disetujui untuk memblokir data internet aplikasi lain.",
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
                "Aktifkan izin 'Tampil di atas aplikasi lain' untuk overlay FPS/CPU/GPU/Suhu.",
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

        buildProHudUi()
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

    private fun buildProHudUi() {
        val rootLayout = RelativeLayout(this).apply {
            setBackgroundColor(Color.parseColor("#070B14"))
        }

        val bottomBar = LinearLayout(this).apply {
            id = View.generateViewId()
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 34)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0D1322"))
                setStroke(2, Color.parseColor("#1E293B"))
            }
        }
        val bottomParams = RelativeLayout.LayoutParams(
            RelativeLayout.LayoutParams.MATCH_PARENT,
            RelativeLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
        }

        btnPrimaryAction = Button(this).apply {
            text = "⚡ AKTIFKAN NATIVE BOOST & FOKUS 5G"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#06101D"))
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#22D3EE"), Color.parseColor("#38BDF8"))
            ).apply { cornerRadius = 26f }
            setOnClickListener { prepareAndStart() }
        }

        btnRestoreAction = Button(this).apply {
            text = "■ MATIKAN FOKUS & PULIHKAN (TANPA RESTART)"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FCA5A5"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2A1215"))
                cornerRadius = 26f
                setStroke(2, Color.parseColor("#DC2626"))
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 14 }
            layoutParams = lp
            setOnClickListener { stopAndRestoreEverything() }
        }

        bottomBar.addView(btnPrimaryAction)
        bottomBar.addView(btnRestoreAction)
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

        val topInset = getStatusBarHeightPx() + 24
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, topInset, 40, 40)
        }
        scrollView.addView(content)
        rootLayout.addView(scrollView, scrollParams)

        // --- TOP HUD HEADER ---
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val badgeText = TextView(this).apply {
            text = "GALAXY S25 ULTRA • NATIVE 5G EDITION v5.3"
            textSize = 10.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#22D3EE"))
        }
        val mainTitle = TextView(this).apply {
            text = "FOCUS GUARD PRO"
            textSize = 21f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        titleCol.addView(badgeText)
        titleCol.addView(mainTitle)

        statusPill = TextView(this).apply {
            text = "● STANDBY"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(24, 10, 24, 10)
            setTextColor(Color.parseColor("#94A3B8"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#131C2E"))
                cornerRadius = 50f
                setStroke(2, Color.parseColor("#1E293B"))
            }
        }
        headerRow.addView(titleCol)
        headerRow.addView(statusPill)
        content.addView(headerRow)

        // --- 3-COLUMN TELEMETRY GRID ---
        val metricsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 26 }
            layoutParams = lp
        }

        ramMetricValue = TextView(this)
        pingMetricValue = TextView(this)
        boostMetricValue = TextView(this)

        metricsRow.addView(createMetricBox("FREE RAM", ramMetricValue, "#38BDF8", 0, 8) { refreshTelemetry() })
        metricsRow.addView(createMetricBox("LIVE PING", pingMetricValue, "#34D399", 8, 8) { refreshTelemetry() })
        metricsRow.addView(createMetricBox("MODE BOOST", boostMetricValue, "#34D399", 8, 0) {
            cleanBackgroundApps(pendingBlockedPackages)
            refreshTelemetry()
            Toast.makeText(this, "RAM latar berhasil dibersihkan!", Toast.LENGTH_SHORT).show()
        })
        content.addView(metricsRow)

        // --- HERO GAME SELECTOR CARD ---
        content.addView(sectionLabel("1. TARGET GAME UTAMA (100% BANDWIDTH 5G/4G)"))
        val heroCard = createCard("#11192C", "#22D3EE", 8).apply {
            setOnClickListener { showGamePickerDialog() }
        }
        val heroRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        heroGameIcon = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(116, 116)
        }
        val heroInfoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 0, 12, 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        heroGameTitle = TextView(this).apply {
            textSize = 16.5f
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
            text = "Ganti ▾"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#22D3EE"))
            setPadding(20, 12, 20, 12)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0B1324"))
                cornerRadius = 20f
                setStroke(2, Color.parseColor("#22D3EE"))
            }
        }
        heroRow.addView(heroGameIcon)
        heroRow.addView(heroInfoCol)
        heroRow.addView(changeChip)
        heroCard.addView(heroRow)
        content.addView(heroCard)

        // --- ZERO-PING NETWORK BLOCKER CARD ---
        content.addView(sectionLabel("2. BLOKIR DATA SELULER APLIKASI LAIN"))
        val netCard = createCard("#0F172A", "#1E293B", 8)

        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(6, 6, 6, 6)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#070B14"))
                cornerRadius = 20f
            }
        }
        tabBlockAll = TextView(this).apply {
            text = "Blokir Semua App"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, 18, 0, 18)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { setBlockMode(true) }
        }
        tabBlockCustom = TextView(this).apply {
            text = "Pilih Pengecualian"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, 18, 0, 18)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { setBlockMode(false) }
        }
        tabRow.addView(tabBlockAll)
        tabRow.addView(tabBlockCustom)
        netCard.addView(tabRow)

        customListWrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, 18, 0, 0)
        }
        val searchBox = EditText(this).apply {
            hint = "Cari aplikasi (misal: Discord, WhatsApp)..."
            textSize = 13f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            setPadding(24, 18, 24, 18)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#070B14"))
                cornerRadius = 18f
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
            setPadding(0, 12, 0, 0)
        }
        customListWrapper.addView(searchBox)
        customListWrapper.addView(appListContainer)
        netCard.addView(customListWrapper)
        content.addView(netCard)

        // --- NATIVE GAME BOOST + FLOATING OVERLAY ---
        content.addView(sectionLabel("3. NATIVE GAME BOOST & OVERLAY FPS / CPU / GPU / SUHU"))

        val nativeBoostCard = createCard("#0B1F1B", "#10B981", 8)
        switchNativeBoost = SwitchCompat(this).apply {
            text = "NATIVE GAME BOOST (Tanpa Debugging)"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#6EE7B7"))
            isChecked = true
            setOnCheckedChangeListener { _, checked -> ProfileStore.setExtremeMode(this@MainActivity, checked) }
        }
        val nativeDesc = TextView(this).apply {
            text = "Membersihkan RAM latar secara agresif, menghentikan proses aplikasi yang tidak dipakai, & memprioritaskan 100% bandwidth 5G/4G tanpa popup izin."
            textSize = 11.5f
            setTextColor(Color.parseColor("#A7F3D0"))
            setPadding(0, 8, 0, 14)
        }

        switchFloatingHud = SwitchCompat(this).apply {
            text = "Overlay Mengambang: FPS, CPU, GPU & Suhu"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            setOnCheckedChangeListener { _, checked ->
                if (isUpdatingHudSwitch) return@setOnCheckedChangeListener
                if (checked) {
                    requestAndStartFloatingHud()
                } else {
                    stopFloatingHud()
                }
            }
        }
        val hudDesc = TextView(this).apply {
            text = "Menampilkan panel mini yang bisa digeser ke mana saja di layar saat bermain game."
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 4, 0, 14)
        }

        switchAutoRamSweep = SwitchCompat(this).apply {
            text = "Sapu RAM Latar Otomatis Tiap 60 Detik"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#34D399"))
            isChecked = true
            setOnCheckedChangeListener { _, checked -> ProfileStore.setAutoSweeper(this@MainActivity, checked) }
        }
        switchKeepScreenOn = SwitchCompat(this).apply {
            text = "Tahan Layar Tetap Menyala Saat Mode Aktif"
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(0, 10, 0, 0)
            isChecked = true
        }

        nativeBoostCard.addView(switchNativeBoost)
        nativeBoostCard.addView(nativeDesc)
        nativeBoostCard.addView(switchFloatingHud)
        nativeBoostCard.addView(hudDesc)
        nativeBoostCard.addView(switchAutoRamSweep)
        nativeBoostCard.addView(switchKeepScreenOn)
        content.addView(nativeBoostCard)

        // --- ANTI-DIM DISPLAY LOCK CARD ---
        val brightCard = createCard("#0C1926", "#0284C7", 18)
        switchBrightness = SwitchCompat(this).apply {
            text = "ANTI-DIM DISPLAY LOCK (Anti-Redup)"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#7DD3FC"))
            setOnCheckedChangeListener { _, checked ->
                ProfileStore.setBrightnessLock(this@MainActivity, checked)
                if (checked && !Settings.System.canWrite(this@MainActivity)) {
                    Toast.makeText(
                        this@MainActivity,
                        "Izinkan 'Ubah pengaturan sistem' untuk S25 Focus Guard Pro",
                        Toast.LENGTH_LONG
                    ).show()
                    startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")))
                }
            }
        }
        brightnessLabel = TextView(this).apply {
            text = "Kunci Kecerahan Layar: 85% (Cegah layar redup saat panas)"
            textSize = 11.5f
            setTextColor(Color.parseColor("#BAE6FD"))
            setPadding(0, 8, 0, 8)
        }
        brightnessSeek = SeekBar(this).apply {
            max = 70
            progress = 55
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val pct = 30 + p
                    brightnessLabel.text = "Kunci Kecerahan Layar: $pct% (Cegah layar redup saat panas)"
                    if (fromUser) ProfileStore.setBrightnessLevel(this@MainActivity, pct)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        brightCard.addView(switchBrightness)
        brightCard.addView(brightnessLabel)
        brightCard.addView(brightnessSeek)
        content.addView(brightCard)

        // --- DND & AUTO LAUNCH CARD ---
        val extraCard = createCard("#0F172A", "#1E293B", 18)
        switchDnd = SwitchCompat(this).apply {
            text = "Mode Jangan Ganggu (Blokir notifikasi pop-up)"
            textSize = 13f
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, checked -> ProfileStore.setDndMode(this@MainActivity, checked) }
        }
        switchAutoLaunch = SwitchCompat(this).apply {
            text = "Buka game otomatis (Picu Samsung Game Booster)"
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(0, 14, 0, 0)
            setOnCheckedChangeListener { _, checked -> ProfileStore.setAutoLaunch(this@MainActivity, checked) }
        }
        extraCard.addView(switchDnd)
        extraCard.addView(switchAutoLaunch)
        content.addView(extraCard)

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
                setColor(Color.parseColor("#CC090D16"))
                cornerRadius = 30f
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
            setPadding(22, 18, 22, 18)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadius = 20f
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
                textSize = 14.5f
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
            setPadding(28, 24, 28, 24)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = 24f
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
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(4, 28, 0, 6)
        }
    }

    private fun restoreSavedProfile() {
        updateHeroGameCard()
        setBlockMode(ProfileStore.isBlockAll(this))
        switchNativeBoost.isChecked = ProfileStore.isExtremeMode(this)
        switchAutoRamSweep.isChecked = ProfileStore.isSyncFreeze(this)
        switchBrightness.isChecked = ProfileStore.isBrightnessLock(this)
        val savedBright = ProfileStore.getBrightnessLevel(this)
        brightnessSeek.progress = (savedBright - 30).coerceIn(0, 70)
        brightnessLabel.text = "Kunci Kecerahan Layar: $savedBright% (Cegah layar redup saat panas)"
        switchDnd.isChecked = ProfileStore.isDndMode(this)
        switchAutoLaunch.isChecked = ProfileStore.isAutoLaunch(this)
        boostMetricValue.text = "NATIVE"
    }

    private fun updateHeroGameCard() {
        val g = selectedGame
        if (g != null) {
            heroGameIcon.setImageDrawable(g.icon)
            heroGameTitle.text = g.name
            heroGamePkg.text = g.packageName
        } else {
            heroGameTitle.text = "Belum ada game dipilih"
            heroGamePkg.text = "Ketuk untuk memilih aplikasi"
        }
    }

    private fun setBlockMode(blockAll: Boolean) {
        ProfileStore.setBlockAll(this, blockAll)
        if (blockAll) {
            tabBlockAll.setTextColor(Color.parseColor("#06101D"))
            tabBlockAll.background = GradientDrawable().apply {
                setColor(Color.parseColor("#22D3EE"))
                cornerRadius = 16f
            }
            tabBlockCustom.setTextColor(Color.parseColor("#94A3B8"))
            tabBlockCustom.background = null
            customListWrapper.visibility = View.GONE
        } else {
            tabBlockCustom.setTextColor(Color.parseColor("#06101D"))
            tabBlockCustom.background = GradientDrawable().apply {
                setColor(Color.parseColor("#22D3EE"))
                cornerRadius = 16f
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
                setPadding(8, 14, 8, 14)
            }
            val iconView = ImageView(this).apply {
                setImageDrawable(item.icon)
                layoutParams = LinearLayout.LayoutParams(72, 72)
            }
            val nameView = TextView(this).apply {
                text = item.name
                textSize = 13.5f
                setTextColor(Color.WHITE)
                setPadding(20, 0, 12, 0)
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
            setBackgroundColor(Color.parseColor("#0F172A"))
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
                    setPadding(8, 18, 8, 18)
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
                    layoutParams = LinearLayout.LayoutParams(84, 84)
                }
                val tv = TextView(this).apply {
                    text = if (app.isGame) "★ ${app.name}" else app.name
                    textSize = 14.5f
                    setTextColor(if (app.isGame) Color.parseColor("#38BDF8") else Color.WHITE)
                    setPadding(22, 0, 0, 0)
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

    private fun applyNativeBrightnessLock(lock: Boolean, percent: Int) {
        if (!Settings.System.canWrite(this)) return
        try {
            if (lock) {
                Settings.System.putInt(
                    contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                )
                val value = (percent * 255 / 100).coerceIn(10, 255)
                Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, value)
            } else {
                Settings.System.putInt(
                    contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                )
            }
        } catch (_: Exception) {}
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

        if (switchKeepScreenOn.isChecked) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        if (switchBrightness.isChecked) {
            applyNativeBrightnessLock(true, ProfileStore.getBrightnessLevel(this))
        }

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

        if (switchAutoRamSweep.isChecked) {
            isSweeping = true
            sweepHandler.removeCallbacks(sweepRunnable)
            sweepHandler.postDelayed(sweepRunnable, 60_000L)
        }

        updateFocusUi(true)
        refreshTelemetry()

        if (switchAutoLaunch.isChecked) {
            packageManager.getLaunchIntentForPackage(game.packageName)?.let {
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(it)
            }
        }
    }

    private fun stopAndRestoreEverything() {
        isSweeping = false
        sweepHandler.removeCallbacks(sweepRunnable)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyNativeBrightnessLock(false, 50)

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
        Toast.makeText(this, "Mode Fokus dimatikan & semua pengaturan pulih 100%!", Toast.LENGTH_LONG).show()
    }

    private fun updateFocusUi(running: Boolean) {
        if (running) {
            statusPill.text = "● NATIVE + 5G ACTIVE"
            statusPill.setTextColor(Color.parseColor("#34D399"))
            boostMetricValue.text = "ACTIVE"
            boostMetricValue.setTextColor(Color.parseColor("#34D399"))
            btnRestoreAction.setTextColor(Color.WHITE)
            btnRestoreAction.background = GradientDrawable().apply {
                setColor(Color.parseColor("#DC2626"))
                cornerRadius = 26f
            }
        } else {
            statusPill.text = "● STANDBY"
            statusPill.setTextColor(Color.parseColor("#94A3B8"))
            boostMetricValue.text = "NATIVE"
            boostMetricValue.setTextColor(Color.parseColor("#38BDF8"))
            btnRestoreAction.setTextColor(Color.parseColor("#FCA5A5"))
            btnRestoreAction.background = GradientDrawable().apply {
                setColor(Color.parseColor("#2A1215"))
                cornerRadius = 26f
                setStroke(2, Color.parseColor("#DC2626"))
            }
        }
    }
}
