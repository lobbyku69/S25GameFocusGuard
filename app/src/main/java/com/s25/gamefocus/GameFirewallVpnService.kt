package com.s25.gamefocus

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import java.io.FileInputStream
import kotlin.concurrent.thread

class GameFirewallVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.s25.gamefocus.START"
        const val ACTION_STOP = "com.s25.gamefocus.STOP"
        const val ACTION_STATE_CHANGED = "com.s25.gamefocus.STATE_CHANGED"
        const val EXTRA_BLOCKED_PACKAGES = "blocked_packages"
        const val EXTRA_GAME_NAME = "game_name"
        const val EXTRA_EXTREME_ACTIVE = "extreme_active"
        const val EXTRA_IS_RUNNING = "is_running"
        private const val CHANNEL_ID = "game_focus_vpn_channel"
        private const val NOTIF_ID = 2501

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private var vpnInterface: ParcelFileDescriptor? = null
    private var drainThread: Thread? = null
    private var sweeperThread: Thread? = null
    private var cellularCallback: ConnectivityManager.NetworkCallback? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopFirewallAndRestore()
            return START_NOT_STICKY
        }

        val blockedPackages = intent?.getStringArrayListExtra(EXTRA_BLOCKED_PACKAGES) ?: arrayListOf()
        val gameName = intent?.getStringExtra(EXTRA_GAME_NAME) ?: "Game Aktif"
        val extremeActive = intent?.getBooleanExtra(EXTRA_EXTREME_ACTIVE, false) ?: false

        if (blockedPackages.isEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundNotification(gameName, blockedPackages.size, extremeActive)
        keepCellularRadioAwake()
        startBlackholeVpn(blockedPackages)
        startAutoSweeperWatchdog(blockedPackages)
        return START_STICKY
    }

    private fun keepCellularRadioAwake() {
        releaseCellularRadio()
        try {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {}
            cm.requestNetwork(req, cb)
            cellularCallback = cb
        } catch (_: Throwable) {
        }
    }

    private fun releaseCellularRadio() {
        try {
            cellularCallback?.let { cb ->
                getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
            }
        } catch (_: Throwable) {
        }
        cellularCallback = null
    }

    private fun startBlackholeVpn(blockedPackages: List<String>) {
        stopVpnInterfaceOnly()

        val builder = Builder()
            .setSession("S25 Focus Guard Pro")
            .addAddress("10.25.0.2", 32)
            .addAddress("fd00:25::2", 128)
            .addRoute("0.0.0.0", 0)
            .addRoute("::", 0)
            .setBlocking(true)

        for (pkg in blockedPackages) {
            if (pkg == packageName) continue
            try {
                builder.addAllowedApplication(pkg)
            } catch (_: PackageManager.NameNotFoundException) {
            }
        }

        vpnInterface = builder.establish() ?: run {
            stopFirewallAndRestore()
            return
        }

        isRunning = true
        notifyState(true)

        val pfd = vpnInterface!!
        drainThread = Thread {
            val input = FileInputStream(pfd.fileDescriptor)
            val buffer = ByteArray(32767)
            try {
                while (!Thread.currentThread().isInterrupted && isRunning) {
                    if (input.read(buffer) < 0) break
                }
            } catch (_: Exception) {
            }
        }.apply {
            name = "S25VpnBlackholeThread"
            isDaemon = true
            start()
        }
    }

    private fun startAutoSweeperWatchdog(blockedPackages: List<String>) {
        sweeperThread?.interrupt()
        if (!ProfileStore.isAutoSweeper(applicationContext)) return

        sweeperThread = Thread {
            try {
                while (!Thread.currentThread().isInterrupted && isRunning) {
                    Thread.sleep(60_000L)
                    if (!isRunning) break
                    val am = getSystemService(ActivityManager::class.java)
                    blockedPackages.forEach { pkg ->
                        try { am?.killBackgroundProcesses(pkg) } catch (_: Exception) {}
                    }
                    if (ProfileStore.isExtremeMode(applicationContext)) {
                        SystemTuner.sweepBlockedApps(applicationContext, blockedPackages)
                    }
                }
            } catch (_: InterruptedException) {
            } catch (_: Throwable) {
            }
        }.apply {
            name = "S25AutoSweeperThread"
            isDaemon = true
            start()
        }
    }

    private fun startForegroundNotification(gameName: String, blockedCount: Int, extremeActive: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "S25 Focus Guard Pro",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }

        val openAppIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, GameFirewallVpnService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )

        val scale = ProfileStore.getRenderScale(this)
        val modeLabel = if (extremeActive) " | EXTREME $scale%" else ""
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("Fokus Aktif: $gameName$modeLabel")
            .setContentText("$blockedCount app diputus • Ketuk tombol untuk matikan tanpa restart")
            .setContentIntent(openAppIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "MATIKAN & PULIHKAN", stopIntent)
            .setOngoing(true)
            .build()

        startForeground(NOTIF_ID, notification)
    }

    private fun stopVpnInterfaceOnly() {
        isRunning = false
        drainThread?.interrupt()
        drainThread = null
        sweeperThread?.interrupt()
        sweeperThread = null
        try {
            vpnInterface?.close()
        } catch (_: Exception) {
        }
        vpnInterface = null
    }

    private fun stopFirewallAndRestore() {
        stopVpnInterfaceOnly()
        releaseCellularRadio()

        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null && nm.isNotificationPolicyAccessGranted &&
            nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
        ) {
            nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        }

        thread {
            SystemTuner.restoreSystemDefaults(applicationContext)
            notifyState(false)
        }

        stopForeground(Service.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun notifyState(running: Boolean) {
        sendBroadcast(Intent(ACTION_STATE_CHANGED).apply {
            setPackage(packageName)
            putExtra(EXTRA_IS_RUNNING, running)
        })
    }

    override fun onRevoke() {
        stopFirewallAndRestore()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopVpnInterfaceOnly()
        releaseCellularRadio()
        notifyState(false)
        super.onDestroy()
    }
}
