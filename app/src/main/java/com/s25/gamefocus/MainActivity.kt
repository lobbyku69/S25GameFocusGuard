package com.s25.gamefocus

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import rikka.shizuku.Shizuku
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    data class AppItem(
        val name: String,
        val packageName: String,
        val isGame: Boolean,
        var isBlocked: Boolean
    )

    private lateinit var installedApps: List<AppItem>
    private lateinit var gameSpinner: Spinner
    private lateinit var statusText: TextView
    private lateinit var shizukuStatusText: TextView
    private lateinit var telemetryText: TextView
    private lateinit var btnShizuku: Button
    private lateinit var manualContainer: LinearLayout
    private lateinit var radioBlockAll: RadioButton
    private lateinit var radioBlockManual: RadioButton
    private lateinit var switchExtreme: Switch
    private lateinit var checkCleanRam: CheckBox
    private lateinit var checkDnd: CheckBox
    private lateinit var checkAutoLaunch: CheckBox
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button

    private var spinnerInitialized = false
    private var pendingBlockedPackages = arrayListOf<String>()
    private var pendingGamePackage = ""
    private var pendingGameName = ""

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            executeBoostAndVpn()
        } else {
            Toast.makeText(this, "Izin VPN lokal wajib disetujui untuk memblokir internet aplikasi lain.", Toast.LENGTH_LONG).show()
        }
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val running = intent?.getBooleanExtra(GameFirewallVpnService.EXTRA_IS_RUNNING, false) ?: false
            updateStatusUi(running)
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { updateShizukuUi() }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread { updateShizukuUi() }
    }

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        runOnUiThread {
            updateShizukuUi()
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "Shizuku terhubung! Mode Extreme 120Hz siap digunakan.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 101)
        }

        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)

        installedApps = loadUserAppsWithSavedProfile()
        buildUi()
        restoreSavedFormState()
        refreshTelemetry()
        updateShizukuUi()
        updateStatusUi(GameFirewallVpnService.isRunning)
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(GameFirewallVpnService.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(stateReceiver, filter)
        }
        updateStatusUi(GameFirewallVpnService.isRunning)
        updateShizukuUi()
        refreshTelemetry()
    }

    override fun onPause() {
        super.onPause()
        unregisterReceiver(stateReceiver)
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        super.onDestroy()
    }

    private fun loadUserAppsWithSavedProfile(): List<AppItem> {
        val pm = packageManager
        val packages = pm.getInstalledApplications(PackageManager.GET_META_DATA)
        val validApps = packages.filter { app ->
            (app.flags and ApplicationInfo.FLAG_SYSTEM) == 0 &&
                app.packageName != packageName &&
                pm.getLaunchIntentForPackage(app.packageName) != null
        }

        val installedSet = validApps.map { it.packageName }.toSet()
        ProfileStore.pruneUninstalledPackages(this, installedSet)
        val unblockedSet = ProfileStore.getUnblockedPackages(this)

        return validApps.map { app ->
            val isGame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                app.category == ApplicationInfo.CATEGORY_GAME
            } else false
            AppItem(
                name = pm.getApplicationLabel(app).toString(),
                packageName = app.packageName,
                isGame = isGame,
                isBlocked = !unblockedSet.contains(app.packageName)
            )
        }.sortedWith(compareByDescending<AppItem> { it.isGame }.thenBy { it.name.lowercase() })
    }

    private fun buildUi() {
        val rootScroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0F17"))
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 52, 44, 64)
        }
        rootScroll.addView(root)

        val title = TextView(this).apply {
            text = "S25 GAME FOCUS GUARD v3.1"
            textSize = 21f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
        }
        root.addView(title)

        val subtitle = TextView(this).apply {
            text = "Zero-Ping Split Tunnel • Extreme 120Hz • Auto Profile"
            textSize = 12.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 4, 0, 24)
        }
        root.addView(subtitle)

        // Kartu Status & Shizuku
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 26, 32, 26)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#141B29"))
                cornerRadius = 26f
                setStroke(2, Color.parseColor("#1E293B"))
            }
        }
        statusText = TextView(this).apply {
            text = "STATUS: NONAKTIF"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F87171"))
        }
        shizukuStatusText = TextView(this).apply {
            text = "Shizuku: Memeriksa..."
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 8, 0, 0)
        }
        telemetryText = TextView(this).apply {
            text = "Memeriksa RAM & Ping..."
            textSize = 12.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 8, 0, 12)
        }

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnShizuku = Button(this).apply {
            text = "Hubungkan Shizuku"
            textSize = 11.5f
            setOnClickListener { requestShizukuAccess() }
        }
        val btnPing = Button(this).apply {
            text = "Cek Ping"
            textSize = 11.5f
            setOnClickListener { refreshTelemetry() }
        }
        btnRow.addView(btnShizuku)
        btnRow.addView(btnPing)

        card.addView(statusText)
        card.addView(shizukuStatusText)
        card.addView(telemetryText)
        card.addView(btnRow)
        root.addView(card)

        // Bagian 1: Pilih Game (Auto-Save)
        root.addView(sectionHeader("1. Game Utama (100% Full Speed & Tersimpan)"))
        gameSpinner = Spinner(this).apply {
            val labels = installedApps.map { if (it.isGame) "[GAME] ${it.name}" else it.name }
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, labels)
            setBackgroundColor(Color.parseColor("#1E293B"))
            setPadding(16, 16, 16, 16)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (spinnerInitialized && position in installedApps.indices) {
                        ProfileStore.setSelectedGame(this@MainActivity, installedApps[position].packageName)
                    }
                    spinnerInitialized = true
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        root.addView(gameSpinner)

        // Bagian 2: Mode Blokir Internet (Auto-Save)
        root.addView(sectionHeader("2. Pemblokiran Internet Aplikasi Lain"))
        val radioGroup = RadioGroup(this)
        radioBlockAll = RadioButton(this).apply {
            text = "Blokir SEMUA aplikasi lain (Otomatis)"
            setTextColor(Color.WHITE)
        }
        radioBlockManual = RadioButton(this).apply {
            text = "Pilih manual (Hapus centang untuk izinkan)"
            setTextColor(Color.WHITE)
        }
        radioGroup.addView(radioBlockAll)
        radioGroup.addView(radioBlockManual)
        root.addView(radioGroup)

        manualContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(24, 12, 12, 12)
        }
        installedApps.forEach { item ->
            val cb = CheckBox(this).apply {
                text = "${item.name}"
                textSize = 13f
                setTextColor(Color.parseColor("#CBD5E1"))
                isChecked = item.isBlocked
                setOnCheckedChangeListener { _, checked ->
                    item.isBlocked = checked
                    val currentUnblocked = ProfileStore.getUnblockedPackages(this@MainActivity)
                    if (checked) {
                        currentUnblocked.remove(item.packageName)
                    } else {
                        currentUnblocked.add(item.packageName)
                    }
                    ProfileStore.setUnblockedPackages(this@MainActivity, currentUnblocked)
                }
            }
            manualContainer.addView(cb)
        }
        root.addView(manualContainer)

        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            val isAll = checkedId == radioBlockAll.id
            ProfileStore.setBlockAll(this, isAll)
            manualContainer.visibility = if (isAll) View.GONE else View.VISIBLE
        }

        // Bagian 3: Extreme Unthrottled Mode
        root.addView(sectionHeader("3. Performa Puncak & Fokus"))
        val extremeCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 22, 28, 22)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#271515"))
                cornerRadius = 22f
                setStroke(2, Color.parseColor("#F97316"))
            }
        }
        switchExtreme = Switch(this).apply {
            text = "MODE EXTREME: Performa Puncak & Abaikan Batas Panas (120Hz + 0x Animasi)"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FDBA74"))
            setOnCheckedChangeListener { _, checked ->
                ProfileStore.setExtremeMode(this@MainActivity, checked)
            }
        }
        val extremeHint = TextView(this).apply {
            text = "Mengunci CPU/GPU puncak, menonaktifkan thermal throttling OS, mengunci 120Hz, & mematikan aplikasi latar belakang via Shizuku. Aktifkan 'Jeda Pengisian Daya USB' di Game Booster jika bermain sambil mengisi daya."
            textSize = 11.5f
            setTextColor(Color.parseColor("#FED7AA"))
            setPadding(0, 10, 0, 0)
        }
        extremeCard.addView(switchExtreme)
        extremeCard.addView(extremeHint)
        root.addView(extremeCard)

        checkCleanRam = CheckBox(this).apply {
            text = "Bersihkan proses latar belakang standar"
            setTextColor(Color.WHITE)
            setPadding(0, 16, 0, 0)
            setOnCheckedChangeListener { _, checked -> ProfileStore.setCleanRam(this@MainActivity, checked) }
        }
        checkDnd = CheckBox(this).apply {
            text = "Aktifkan Jangan Ganggu (Sembunyikan pop-up notifikasi)"
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, checked -> ProfileStore.setDndMode(this@MainActivity, checked) }
        }
        checkAutoLaunch = CheckBox(this).apply {
            text = "Buka game otomatis (Picu Samsung Game Booster)"
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, checked -> ProfileStore.setAutoLaunch(this@MainActivity, checked) }
        }
        root.addView(checkCleanRam)
        root.addView(checkDnd)
        root.addView(checkAutoLaunch)

        // Tombol Aksi Utama
        btnStart = Button(this).apply {
            text = "AKTIFKAN FOKUS & MAIN SEKARANG"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0B0F17"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#22D3EE"))
                cornerRadius = 24f
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 32 }
            layoutParams = lp
            setOnClickListener { prepareAndStart() }
        }
        root.addView(btnStart)

        btnStop = Button(this).apply {
            text = "MATIKAN BLOKIR & PULIHKAN PERANGKAT"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EF4444"))
                cornerRadius = 24f
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 18 }
            layoutParams = lp
            setOnClickListener { stopFocusMode() }
        }
        root.addView(btnStop)

        setContentView(rootScroll)
    }

    private fun restoreSavedFormState() {
        val savedGamePkg = ProfileStore.getSelectedGame(this)
        if (savedGamePkg.isNotEmpty()) {
            val idx = installedApps.indexOfFirst { it.packageName == savedGamePkg }
            if (idx >= 0) {
                gameSpinner.setSelection(idx)
            }
        }

        val blockAll = ProfileStore.isBlockAll(this)
        radioBlockAll.isChecked = blockAll
        radioBlockManual.isChecked = !blockAll
        manualContainer.visibility = if (blockAll) View.GONE else View.VISIBLE

        switchExtreme.isChecked = ProfileStore.isExtremeMode(this)
        checkCleanRam.isChecked = ProfileStore.isCleanRam(this)
        checkDnd.isChecked = ProfileStore.isDndMode(this)
        checkAutoLaunch.isChecked = ProfileStore.isAutoLaunch(this)
    }

    private fun sectionHeader(label: String): TextView {
        return TextView(this).apply {
            text = label
            textSize = 14.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, 28, 0, 10)
        }
    }

    private fun updateShizukuUi() {
        when {
            SystemTuner.isShizukuReady() -> {
                shizukuStatusText.text = "Shizuku: TERHUBUNG (Mode Extreme Siap)"
                shizukuStatusText.setTextColor(Color.parseColor("#34D399"))
                btnShizuku.visibility = View.GONE
            }
            SystemTuner.isShizukuBinderAlive() -> {
                shizukuStatusText.text = "Shizuku: AKTIF (Belum Diizinkan)"
                shizukuStatusText.setTextColor(Color.parseColor("#FBBF24"))
                btnShizuku.visibility = View.VISIBLE
                btnShizuku.text = "Izinkan Shizuku"
            }
            else -> {
                shizukuStatusText.text = "Shizuku: BELUM JALAN (Jalankan aplikasi Shizuku dulu)"
                shizukuStatusText.setTextColor(Color.parseColor("#94A3B8"))
                btnShizuku.visibility = View.VISIBLE
                btnShizuku.text = "Cek Shizuku"
            }
        }
    }

    private fun requestShizukuAccess() {
        if (!SystemTuner.isShizukuBinderAlive()) {
            Toast.makeText(this, "Buka aplikasi Shizuku terlebih dahulu dan tekan 'Mulai'.", Toast.LENGTH_LONG).show()
            updateShizukuUi()
            return
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Shizuku.requestPermission(2502)
        } else {
            updateShizukuUi()
        }
    }

    private fun refreshTelemetry() {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val availGb = memInfo.availMem / (1024.0 * 1024.0 * 1024.0)
        val totalGb = memInfo.totalMem / (1024.0 * 1024.0 * 1024.0)

        telemetryText.text = String.format("RAM Bebas: %.1f GB / %.1f GB | Mengukur ping...", availGb, totalGb)
        thread {
            val pingMs = try {
                val start = System.currentTimeMillis()
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("1.1.1.1", 53), 2000)
                }
                "${System.currentTimeMillis() - start} ms"
            } catch (_: Exception) {
                "Timeout"
            }
            runOnUiThread {
                telemetryText.text = String.format("RAM Bebas: %.1f GB / %.1f GB | Ping: %s", availGb, totalGb, pingMs)
            }
        }
    }

    private fun prepareAndStart() {
        if (installedApps.isEmpty()) {
            Toast.makeText(this, "Tidak ada aplikasi yang terdeteksi.", Toast.LENGTH_SHORT).show()
            return
        }

        val selectedGame = installedApps[gameSpinner.selectedItemPosition]
        pendingGamePackage = selectedGame.packageName
        pendingGameName = selectedGame.name
        ProfileStore.setSelectedGame(this, pendingGamePackage)

        val blocked = arrayListOf<String>()
        if (radioBlockAll.isChecked) {
            installedApps.forEach {
                if (it.packageName != pendingGamePackage) blocked.add(it.packageName)
            }
        } else {
            installedApps.forEach {
                if (it.isBlocked && it.packageName != pendingGamePackage) blocked.add(it.packageName)
            }
        }

        if (blocked.isEmpty()) {
            Toast.makeText(this, "Minimal satu aplikasi harus diblokir.", Toast.LENGTH_SHORT).show()
            return
        }
        pendingBlockedPackages = blocked

        if (checkDnd.isChecked) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (!nm.isNotificationPolicyAccessGranted) {
                Toast.makeText(this, "Izinkan akses Jangan Ganggu untuk S25 Game Focus Guard", Toast.LENGTH_LONG).show()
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
        val wantExtreme = switchExtreme.isChecked
        val shizukuOk = SystemTuner.isShizukuReady()

        if (wantExtreme && !shizukuOk) {
            Toast.makeText(this, "Shizuku belum aktif: menjalankan pemblokir internet & booster standar.", Toast.LENGTH_LONG).show()
        }

        if (checkCleanRam.isChecked) {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            pendingBlockedPackages.forEach { pkg ->
                try {
                    am.killBackgroundProcesses(pkg)
                } catch (_: Exception) {
                }
            }
        }

        if (checkDnd.isChecked) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.isNotificationPolicyAccessGranted) {
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
            }
        }

        // Jalankan Shizuku Extreme Mode + VPN Lokal
        thread {
            val extremeApplied = if (wantExtreme && shizukuOk) {
                SystemTuner.applyExtremePerformance(applicationContext, pendingGamePackage, pendingBlockedPackages)
            } else false

            runOnUiThread {
                val serviceIntent = Intent(this, GameFirewallVpnService::class.java).apply {
                    action = GameFirewallVpnService.ACTION_START
                    putStringArrayListExtra(GameFirewallVpnService.EXTRA_BLOCKED_PACKAGES, pendingBlockedPackages)
                    putExtra(GameFirewallVpnService.EXTRA_GAME_NAME, pendingGameName)
                    putExtra(GameFirewallVpnService.EXTRA_EXTREME_ACTIVE, extremeApplied)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(serviceIntent)
                } else {
                    startService(serviceIntent)
                }

                if (checkAutoLaunch.isChecked && pendingGamePackage.isNotEmpty()) {
                    val launchIntent = packageManager.getLaunchIntentForPackage(pendingGamePackage)
                    if (launchIntent != null) {
                        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(launchIntent)
                    }
                }
            }
        }
    }

    private fun stopFocusMode() {
        val stopIntent = Intent(this, GameFirewallVpnService::class.java).apply {
            action = GameFirewallVpnService.ACTION_STOP
        }
        startService(stopIntent)
        updateStatusUi(false)
        Toast.makeText(this, "Internet, suhu sistem, dan layar adaptif telah dipulihkan.", Toast.LENGTH_SHORT).show()
    }

    private fun updateStatusUi(running: Boolean) {
        if (running) {
            statusText.text = "STATUS: AKTIF (FOKUS & BOOST BERJALAN)"
            statusText.setTextColor(Color.parseColor("#34D399"))
            btnStop.isEnabled = true
            btnStop.alpha = 1.0f
        } else {
            statusText.text = "STATUS: NONAKTIF"
            statusText.setTextColor(Color.parseColor("#F87171"))
            btnStop.isEnabled = false
            btnStop.alpha = 0.45f
        }
    }
}
