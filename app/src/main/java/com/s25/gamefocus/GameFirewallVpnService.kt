package com.s25.gamefocus

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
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
        startBlackholeVpn(blockedPackages)
        return START_STICKY
    }

    private fun startBlackholeVpn(blockedPackages: List<String>) {
        stopVpnInterfaceOnly()

        val builder = Builder()
            .setSession("S25 Game Focus Guard")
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

    private fun startForegroundNotification(gameName: String, blockedCount: Int, extremeActive: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "S25 Game Focus Guard",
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

        val modeLabel = if (extremeActive) " | EXTREME 120Hz" else ""
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("Fokus Aktif: $gameName$modeLabel")
            .setContentText("$blockedCount aplikasi diputus dari internet")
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
        try {
            vpnInterface?.close()
        } catch (_: Exception) {
        }
        vpnInterface = null
    }

    private fun stopFirewallAndRestore() {
        stopVpnInterfaceOnly()
        notifyState(false)

        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null && nm.isNotificationPolicyAccessGranted &&
            nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
        ) {
            nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        }

        thread {
            SystemTuner.restoreSystemDefaults(applicationContext)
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
        notifyState(false)
        super.onDestroy()
    }
}
