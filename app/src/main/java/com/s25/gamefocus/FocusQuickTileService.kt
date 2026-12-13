package com.s25.gamefocus

import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlin.concurrent.thread

class FocusQuickTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileVisual()
    }

    override fun onClick() {
        super.onClick()
        val isActive = GameFirewallVpnService.isRunning || ProfileStore.isExtremeApplied(this)
        if (isActive) {
            startService(Intent(this, GameFirewallVpnService::class.java).apply {
                action = GameFirewallVpnService.ACTION_STOP
            })
            thread {
                SystemTuner.restoreSystemDefaults(applicationContext)
                syncTileVisual()
            }
            updateTile(false)
        } else {
            val savedGamePkg = ProfileStore.getSelectedGame(this)
            if (savedGamePkg.isEmpty() || VpnService.prepare(this) != null) {
                openMainApp()
                return
            }

            val pm = packageManager
            val allUserApps = pm.getInstalledApplications(PackageManager.GET_META_DATA).filter {
                (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 &&
                    it.packageName != packageName &&
                    pm.getLaunchIntentForPackage(it.packageName) != null
            }
            val unblocked = ProfileStore.getUnblockedPackages(this)
            val blockAll = ProfileStore.isBlockAll(this)
            val blocked = ArrayList<String>()
            allUserApps.forEach { app ->
                if (app.packageName != savedGamePkg) {
                    if (blockAll || !unblocked.contains(app.packageName)) {
                        blocked.add(app.packageName)
                    }
                }
            }
            if (blocked.isEmpty()) {
                openMainApp()
                return
            }

            val gameName = try {
                pm.getApplicationLabel(pm.getApplicationInfo(savedGamePkg, 0)).toString()
            } catch (_: Throwable) {
                savedGamePkg
            }

            updateTile(true)
            thread {
                val extremeOk = SystemTuner.applyPerformanceAndDisplay(
                    context = applicationContext,
                    gamePackage = savedGamePkg,
                    blockedPackages = blocked,
                    useExtremeAdb = ProfileStore.isExtremeMode(applicationContext),
                    renderScalePercent = ProfileStore.getRenderScale(applicationContext),
                    disableWifiScan = ProfileStore.isDisableWifiScan(applicationContext),
                    useGamingDns = ProfileStore.isGamingDns(applicationContext),
                    freezeSync = ProfileStore.isSyncFreeze(applicationContext),
                    lockBrightness = ProfileStore.isBrightnessLock(applicationContext),
                    brightnessPercent = ProfileStore.getBrightnessLevel(applicationContext)
                )

                val svc = Intent(this, GameFirewallVpnService::class.java).apply {
                    action = GameFirewallVpnService.ACTION_START
                    putStringArrayListExtra(GameFirewallVpnService.EXTRA_BLOCKED_PACKAGES, blocked)
                    putExtra(GameFirewallVpnService.EXTRA_GAME_NAME, gameName)
                    putExtra(GameFirewallVpnService.EXTRA_EXTREME_ACTIVE, extremeOk)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svc)
                } else {
                    startService(svc)
                }
            }
        }
    }

    private fun openMainApp() {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this, 0, launchIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(launchIntent)
        }
    }

    private fun syncTileVisual() {
        val active = GameFirewallVpnService.isRunning || ProfileStore.isExtremeApplied(this)
        updateTile(active)
    }

    private fun updateTile(active: Boolean) {
        qsTile?.apply {
            state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = if (active) "Focus Guard: ON" else "Focus Guard: OFF"
            updateTile()
        }
    }
}
