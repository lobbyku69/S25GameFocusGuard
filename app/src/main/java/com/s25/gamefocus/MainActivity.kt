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
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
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
    private lateinit var adbMetricValue: TextView
    private lateinit var adbSubtitleText: TextView
    private lateinit var btnOneClickAdb: Button
    private lateinit var btnFirstSetupAdb: Button

    private lateinit var heroGameIcon: ImageView
    private lateinit var heroGameTitle: TextView
    private lateinit var heroGamePkg: TextView

    private lateinit var tabBlockAll: TextView
    private lateinit var tabBlockCustom: TextView
    private lateinit var customListWrapper: LinearLayout
    private lateinit var appListContainer: LinearLayout

    private lateinit var switchExtreme: SwitchCompat
    private lateinit var scaleBtn100: TextView
    private lateinit var scaleBtn85: TextView
    private lateinit var scaleBtn75: TextView
    private lateinit var switchWifiScanDns: SwitchCompat
    private lateinit var switchSyncSweeper: SwitchCompat
    private lateinit var switchBrightness: SwitchCompat
    private lateinit var brightnessLabel: TextView
    private lateinit var brightnessSeek: SeekBar
    private lateinit var switchDnd: SwitchCompat
    private lateinit var switchAutoLaunch: SwitchCompat

    private lateinit var btnPrimaryAction: Button
    private lateinit var btnRestoreAction: Button

    private var pendingBlockedPackages = arrayListOf<String>()

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            executeBoostAndVpn()
        } else {
            Toast.makeText(this, "Izin VPN lokal wajib disetujui untuk memblokir data internet aplikasi lain.", Toast.LENGTH_LONG).show()
        }
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val running = intent?.getBooleanExtra(GameFirewallVpnService.EXTRA_IS_RUNNING, false) ?: false
            updateFocusUi(running || ProfileStore.isExtremeApplied(this@MainActivity))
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
        updateFocusUi(GameFirewallVpnService.isRunning || ProfileStore.isExtremeApplied(this))

        LocalAdbEngine.startDiscovery(this) {
            runOnUiThread { updateAdbStatusUi() }
        }
        checkAdbSilently()
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(GameFirewallVpnService.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(stateReceiver, filter)
        }
        updateFocusUi(GameFirewallVpnService.isRunning || ProfileStore.isExtremeApplied(this))
        checkAdbSilently()
        refreshTelemetry()
    }

    override fun onPause() {
        super.onPause()
        unregisterReceiver(stateReceiver)
    }

    override fun onDestroy() {
        LocalAdbEngine.stopDiscovery()
        super.onDestroy()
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
            text = "⚡ AKTIFKAN PERFORMA PUNCAK & FOKUS"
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
            text = "■ MATIKAN SEMUA TWEAK & PULIHKAN (TANPA RESTART)"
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
            text = "GALAXY S25 ULTRA • 5G / DATA EDITION v5.1"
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
        adbMetricValue = TextView(this)

        metricsRow.addView(createMetricBox("FREE RAM", ramMetricValue, "#38BDF8", 0, 8) { refreshTelemetry() })
        metricsRow.addView(createMetricBox("LIVE PING", pingMetricValue, "#34D399", 8, 8) { refreshTelemetry() })
        metricsRow.addView(createMetricBox("ADB ENGINE", adbMetricValue, "#FBBF24", 8, 0) { oneClickConnectEngine() })
        content.addView(metricsRow)

        // --- 1-CLICK ENGINE CARD ---
        val adbCard = createCard("#0F172A", "#1E293B", 22)
        val adbHeader = TextView(this).apply {
            text = "ENGINE SISTEM INTERNAL (1-KLIK TANPA KODE)"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
        }
        adbSubtitleText = TextView(this).apply {
            text = "Memeriksa koneksi engine otomatis..."
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 6, 0, 16)
        }
        val adbBtnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnOneClickAdb = Button(this).apply {
            text = "⚡ 1-Klik Hubungkan"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#06101D"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#34D399"))
                cornerRadius = 18f
            }
            setPadding(26, 8, 26, 8)
            setOnClickListener { oneClickConnectEngine() }
        }
        btnFirstSetupAdb = Button(this).apply {
            text = "Setup Awal (1x)"
            textSize = 11.5f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = 18f
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = 14 }
            layoutParams = lp
            setPadding(24, 8, 24, 8)
            setOnClickListener { showFirstTimeSetupDialog() }
        }
        adbBtnRow.addView(btnOneClickAdb)
        adbBtnRow.addView(btnFirstSetupAdb)
        adbCard.addView(adbHeader)
        adbCard.addView(adbSubtitleText)
        adbCard.addView(adbBtnRow)
        content.addView(adbCard)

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

        // --- EXTREME UNTHROTTLED, RENDER SCALE & MOBILE DATA TUNING ---
        content.addView(sectionLabel("3. PERFORMA PUNCAK, SKALA RENDER & DATA 5G/4G"))

        val extremeCard = createCard("#1F1012", "#F97316", 8)
        switchExtreme = SwitchCompat(this).apply {
            text = "EXTREME UNTHROTTLED (CPU/GPU Puncak + Bypass Suhu OS)"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FDBA74"))
            setOnCheckedChangeListener { _, checked -> ProfileStore.setExtremeMode(this@MainActivity, checked) }
        }
        val extremeDesc = TextView(this).apply {
            text = "Mengunci frekuensi puncak CPU/GPU, menonaktifkan thermal throttling OS, mengunci 120Hz konstan, animasi 0x, & membekukan aplikasi terblokir."
            textSize = 11.5f
            setTextColor(Color.parseColor("#FED7AA"))
            setPadding(0, 8, 0, 18)
        }

        val scaleLabel = TextView(this).apply {
            text = "Skala Render Internal Game (Ringankan GPU & Panas 5G):"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 10)
        }
        val scaleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(6, 6, 6, 6)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#11090A"))
                cornerRadius = 18f
            }
        }
        scaleBtn100 = createScalePill("100% Native") { setRenderScaleChoice(100) }
        scaleBtn85 = createScalePill("85% Pro (Rekomendasi)") { setRenderScaleChoice(85) }
        scaleBtn75 = createScalePill("75% Ultra") { setRenderScaleChoice(75) }
        scaleRow.addView(scaleBtn100)
        scaleRow.addView(scaleBtn85)
        scaleRow.addView(scaleBtn75)

        extremeCard.addView(switchExtreme)
        extremeCard.addView(extremeDesc)
        extremeCard.addView(scaleLabel)
        extremeCard.addView(scaleRow)
        content.addView(extremeCard)

        // --- ANTI-PING SPIKE 5G/4G & ANTI-STUTTER CARD ---
        val mobileOptCard = createCard("#0F172A", "#1E293B", 18)
        switchWifiScanDns = SwitchCompat(this).apply {
            text = "Matikan Wi-Fi Scan Latar & Pakai DNS 1.1.1.1"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            setOnCheckedChangeListener { _, checked ->
                ProfileStore.setDisableWifiScan(this@MainActivity, checked)
                ProfileStore.setGamingDns(this@MainActivity, checked)
            }
        }
        val wifiScanDesc = TextView(this).apply {
            text = "Mencegah sistem memindai Wi-Fi tersembunyi saat Anda bermain memakai data seluler 5G/4G."
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 4, 0, 16)
        }

        switchSyncSweeper = SwitchCompat(this).apply {
            text = "Bekukan Auto-Sync & Sapu RAM Tiap 60 Detik"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#34D399"))
            setOnCheckedChangeListener { _, checked ->
                ProfileStore.setSyncFreeze(this@MainActivity, checked)
                ProfileStore.setAutoSweeper(this@MainActivity, checked)
            }
        }
        val syncDesc = TextView(this).apply {
            text = "Menahan sinkronisasi cloud & mematikan ulang aplikasi yang mencoba bangun di tengah pertandingan."
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 4, 0, 0)
        }

        mobileOptCard.addView(switchWifiScanDns)
        mobileOptCard.addView(wifiScanDesc)
        mobileOptCard.addView(switchSyncSweeper)
        mobileOptCard.addView(syncDesc)
        content.addView(mobileOptCard)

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
                    Toast.makeText(this@MainActivity, "Izinkan 'Ubah pengaturan sistem' untuk S25 Focus Guard Pro", Toast.LENGTH_LONG).show()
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

    private fun createScalePill(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(8, 16, 8, 16)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onClick() }
        }
    }

    private fun setRenderScaleChoice(percent: Int) {
        ProfileStore.setRenderScale(this, percent)
        val pills = listOf(100 to scaleBtn100, 85 to scaleBtn85, 75 to scaleBtn75)
        pills.forEach { (pct, view) ->
            if (pct == percent) {
                view.setTextColor(Color.parseColor("#06101D"))
                view.background = GradientDrawable().apply {
                    setColor(Color.parseColor("#FB923C"))
                    cornerRadius = 14f
                }
            } else {
                view.setTextColor(Color.parseColor("#FED7AA"))
                view.background = null
            }
        }
    }

    private fun oneClickConnectEngine() {
        btnOneClickAdb.isEnabled = false
        btnOneClickAdb.text = "⏳ Menghubungkan..."
        thread {
            val ok = LocalAdbEngine.testConnection(applicationContext)
            runOnUiThread {
                btnOneClickAdb.isEnabled = true
                btnOneClickAdb.text = "⚡ 1-Klik Hubungkan"
                updateAdbStatusUi()
                if (ok) {
                    Toast.makeText(this, "Engine terhubung! Siap dipakai di Wi-Fi maupun 5G/4G.", Toast.LENGTH_SHORT).show()
                } else {
                    showManualConnectPortDialog()
                }
            }
        }
    }

    private fun showManualConnectPortDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 12)
        }
        val hintMsg = if (LocalAdbEngine.lastConnectHint.isNotBlank()) {
            "${LocalAdbEngine.lastConnectHint}\n\nMasukkan 5 angka terakhir pada bagian 'Alamat IP & Port' di menu Proses debug nirkabel (tanpa kode pairing):"
        } else {
            "Masukkan 5 angka terakhir pada bagian 'Alamat IP & Port' di menu Proses debug nirkabel (tanpa kode pairing):"
        }
        val info = TextView(this).apply {
            text = hintMsg
            textSize = 12.5f
            setPadding(0, 0, 0, 16)
        }
        val portInput = EditText(this).apply {
            hint = "Contoh: 44381"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            if (LocalAdbEngine.discoveredConnectPort > 0) {
                setText(LocalAdbEngine.discoveredConnectPort.toString())
            }
        }
        box.addView(info)
        box.addView(portInput)

        AlertDialog.Builder(this)
            .setTitle("Port Koneksi Debugging Nirkabel")
            .setView(box)
            .setPositiveButton("Hubungkan") { _, _ ->
                val port = portInput.text.toString().trim().toIntOrNull() ?: -1
                if (port <= 0) {
                    Toast.makeText(this, "Masukkan 5 digit nomor port koneksi.", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                btnOneClickAdb.isEnabled = false
                btnOneClickAdb.text = "⏳ Menghubungkan..."
                thread {
                    val ok = LocalAdbEngine.connectWithManualPort(applicationContext, port)
                    runOnUiThread {
                        btnOneClickAdb.isEnabled = true
                        btnOneClickAdb.text = "⚡ 1-Klik Hubungkan"
                        updateAdbStatusUi()
                        if (ok) {
                            Toast.makeText(this, "Berhasil terhubung ke port $port!", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(this, LocalAdbEngine.lastConnectHint, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .setNeutralButton("Cek Port di Pengaturan") { _, _ ->
                openDeveloperOptions()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun openDeveloperOptions() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        } catch (_: Throwable) {
            try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Throwable) {}
        }
    }

    private fun showFirstTimeSetupDialog() {
        val options = arrayOf(
            "1. Tanpa Kode Sama Sekali (1x via Kabel PC: adb tcpip 5555)",
            "2. Tanpa PC (Pairing Nirkabel 1x Saja via Wi-Fi / Hotspot)"
        )
        AlertDialog.Builder(this)
            .setTitle("Pilih Setup Awal (Cukup 1x)")
            .setItems(options) { _, which ->
                if (which == 0) {
                    AlertDialog.Builder(this)
                        .setTitle("Setup 1x Tanpa Kode (Via PC)")
                        .setMessage("1. Hubungkan S25 Ultra ke PC lewat kabel USB.\n2. Jalankan perintah berikut di terminal/CMD PC:\n\nadb tcpip 5555\n\n3. Cabut kabel USB. Jalur lokal terkunci untuk 5G/4G hingga HP di-restart.")
                        .setPositiveButton("Tes 1-Klik Sekarang") { _, _ -> oneClickConnectEngine() }
                        .setNegativeButton("Tutup", null)
                        .show()
                } else {
                    showWirelessPairingDialog()
                }
            }
            .show()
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
        switchExtreme.isChecked = ProfileStore.isExtremeMode(this)
        setRenderScaleChoice(ProfileStore.getRenderScale(this))
        switchWifiScanDns.isChecked = ProfileStore.isDisableWifiScan(this)
        switchSyncSweeper.isChecked = ProfileStore.isSyncFreeze(this)
        switchBrightness.isChecked = ProfileStore.isBrightnessLock(this)
        val savedBright = ProfileStore.getBrightnessLevel(this)
        brightnessSeek.progress = (savedBright - 30).coerceIn(0, 70)
        brightnessLabel.text = "Kunci Kecerahan Layar: $savedBright% (Cegah layar redup saat panas)"
        switchDnd.isChecked = ProfileStore.isDndMode(this)
        switchAutoLaunch.isChecked = ProfileStore.isAutoLaunch(this)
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

    private fun showWirelessPairingDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 28, 40, 16)
        }
        val info = TextView(this).apply {
            text = "Hanya 1x. Buka Opsi Pengembang → Debugging Nirkabel → Pasangkan perangkat dengan kode penyandingan, lalu isi:"
            textSize = 12.5f
            setPadding(0, 0, 0, 20)
        }
        val portInput = EditText(this).apply {
            hint = "Port Pairing (5 angka terakhir)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            if (LocalAdbEngine.discoveredPairingPort > 0) {
                setText(LocalAdbEngine.discoveredPairingPort.toString())
            }
        }
        val codeInput = EditText(this).apply {
            hint = "Kode Pairing 6 Digit"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        box.addView(info)
        box.addView(portInput)
        box.addView(codeInput)

        AlertDialog.Builder(this)
            .setTitle("Pairing Awal (1x Saja)")
            .setView(box)
            .setPositiveButton("Pasangkan") { _, _ ->
                val port = portInput.text.toString().trim().toIntOrNull() ?: -1
                val code = codeInput.text.toString().trim()
                if (port <= 0 || code.length != 6) {
                    Toast.makeText(this, "Masukkan port dan 6 digit kode yang valid.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                Toast.makeText(this, "Menyandingkan...", Toast.LENGTH_SHORT).show()
                thread {
                    val res = LocalAdbEngine.pairWithCode(applicationContext, port, code)
                    runOnUiThread {
                        Toast.makeText(this, res.second, Toast.LENGTH_LONG).show()
                        updateAdbStatusUi()
                    }
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun checkAdbSilently() {
        thread {
            LocalAdbEngine.testConnection(applicationContext)
            runOnUiThread { updateAdbStatusUi() }
        }
    }

    private fun updateAdbStatusUi() {
        if (LocalAdbEngine.isEngineConnected) {
            adbMetricValue.text = "ACTIVE"
            adbMetricValue.setTextColor(Color.parseColor("#34D399"))
            adbSubtitleText.text = "Engine terhubung! Siap menjalankan Extreme Mode di Wi-Fi maupun 5G/4G."
            adbSubtitleText.setTextColor(Color.parseColor("#34D399"))
        } else {
            adbMetricValue.text = "READY"
            adbMetricValue.setTextColor(Color.parseColor("#FBBF24"))
            adbSubtitleText.text = if (LocalAdbEngine.lastConnectHint.isNotBlank()) {
                LocalAdbEngine.lastConnectHint
            } else {
                "Ketuk '1-Klik Hubungkan' sebelum mematikan Wi-Fi (jika HP baru di-restart)."
            }
            adbSubtitleText.setTextColor(Color.parseColor("#94A3B8"))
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

        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        pendingBlockedPackages.forEach { pkg ->
            try { am.killBackgroundProcesses(pkg) } catch (_: Exception) {}
        }

        if (switchDnd.isChecked) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.isNotificationPolicyAccessGranted) {
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
            }
        }

        thread {
            val extremeOk = SystemTuner.applyPerformanceAndDisplay(
                context = applicationContext,
                gamePackage = game.packageName,
                blockedPackages = pendingBlockedPackages,
                useExtremeAdb = switchExtreme.isChecked,
                renderScalePercent = ProfileStore.getRenderScale(applicationContext),
                disableWifiScan = ProfileStore.isDisableWifiScan(applicationContext),
                useGamingDns = ProfileStore.isGamingDns(applicationContext),
                freezeSync = ProfileStore.isSyncFreeze(applicationContext),
                lockBrightness = switchBrightness.isChecked,
                brightnessPercent = ProfileStore.getBrightnessLevel(applicationContext)
            )

            runOnUiThread {
                updateAdbStatusUi()
                updateFocusUi(true)
                val serviceIntent = Intent(this, GameFirewallVpnService::class.java).apply {
                    action = GameFirewallVpnService.ACTION_START
                    putStringArrayListExtra(GameFirewallVpnService.EXTRA_BLOCKED_PACKAGES, pendingBlockedPackages)
                    putExtra(GameFirewallVpnService.EXTRA_GAME_NAME, game.name)
                    putExtra(GameFirewallVpnService.EXTRA_EXTREME_ACTIVE, extremeOk)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(serviceIntent)
                } else {
                    startService(serviceIntent)
                }

                if (switchAutoLaunch.isChecked) {
                    packageManager.getLaunchIntentForPackage(game.packageName)?.let {
                        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(it)
                    }
                }
            }
        }
    }

    private fun stopAndRestoreEverything() {
        Toast.makeText(this, "Memulihkan CPU/GPU, suhu OS, skala 100%, & internet...", Toast.LENGTH_SHORT).show()
        startService(Intent(this, GameFirewallVpnService::class.java).apply {
            action = GameFirewallVpnService.ACTION_STOP
        })
        thread {
            val adbRestored = SystemTuner.restoreSystemDefaults(applicationContext)
            runOnUiThread {
                updateFocusUi(false)
                val msg = if (adbRestored) {
                    "Semua tweak berhasil dimatikan & sistem pulih 100%! Tidak perlu restart HP."
                } else {
                    "Internet & layar dipulihkan (ADB sedang terputus)."
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun updateFocusUi(running: Boolean) {
        if (running) {
            statusPill.text = "● EXTREME + 5G ACTIVE"
            statusPill.setTextColor(Color.parseColor("#34D399"))
            btnRestoreAction.setTextColor(Color.WHITE)
            btnRestoreAction.background = GradientDrawable().apply {
                setColor(Color.parseColor("#DC2626"))
                cornerRadius = 26f
            }
        } else {
            statusPill.text = "● STANDBY"
            statusPill.setTextColor(Color.parseColor("#94A3B8"))
            btnRestoreAction.setTextColor(Color.parseColor("#FCA5A5"))
            btnRestoreAction.background = GradientDrawable().apply {
                setColor(Color.parseColor("#2A1215"))
                cornerRadius = 26f
                setStroke(2, Color.parseColor("#DC2626"))
            }
        }
    }
}
