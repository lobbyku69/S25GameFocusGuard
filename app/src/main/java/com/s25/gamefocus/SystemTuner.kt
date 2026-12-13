package com.s25.gamefocus

import android.content.ContentResolver
import android.content.Context
import android.provider.Settings

object SystemTuner {

    private val pkgRegex = Regex("^[a-zA-Z0-9._]+$")

    fun applyPerformanceAndDisplay(
        context: Context,
        gamePackage: String,
        blockedPackages: List<String>,
        useExtremeAdb: Boolean,
        renderScalePercent: Int,
        disableWifiScan: Boolean,
        useGamingDns: Boolean,
        freezeSync: Boolean,
        lockBrightness: Boolean,
        brightnessPercent: Int
    ): Boolean {
        val adbConnected = if (useExtremeAdb) LocalAdbEngine.testConnection(context) else false

        // 1. Simpan seluruh nilai awal sistem agar bisa dipulihkan 100% tanpa restart
        if (!ProfileStore.isSnapshotActive(context)) {
            val origMinRr = if (adbConnected) {
                LocalAdbEngine.runShellCommand(context, "settings get system min_refresh_rate").ifBlank { "null" }
            } else "null"
            val origPeakRr = if (adbConnected) {
                LocalAdbEngine.runShellCommand(context, "settings get system peak_refresh_rate").ifBlank { "null" }
            } else "null"
            val origWinAnim = if (adbConnected) {
                LocalAdbEngine.runShellCommand(context, "settings get global window_animation_scale").ifBlank { "1.0" }
            } else "1.0"
            val origTransAnim = if (adbConnected) {
                LocalAdbEngine.runShellCommand(context, "settings get global transition_animation_scale").ifBlank { "1.0" }
            } else "1.0"
            val origDurAnim = if (adbConnected) {
                LocalAdbEngine.runShellCommand(context, "settings get global animator_duration_scale").ifBlank { "1.0" }
            } else "1.0"
            val origWifiScan = if (adbConnected) {
                LocalAdbEngine.runShellCommand(context, "settings get global wifi_scan_always_enabled").ifBlank { "1" }
            } else "1"
            val origDnsMode = if (adbConnected) {
                LocalAdbEngine.runShellCommand(context, "settings get global private_dns_mode").ifBlank { "null" }
            } else "null"
            val origDnsSpec = if (adbConnected) {
                LocalAdbEngine.runShellCommand(context, "settings get global private_dns_specifier").ifBlank { "null" }
            } else "null"

            val origMasterSync = try {
                ContentResolver.getMasterSyncAutomatically()
            } catch (_: Throwable) { true }

            val origBrightMode = try {
                Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE)
            } catch (_: Throwable) { 1 }
            val origBrightVal = try {
                Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
            } catch (_: Throwable) { 128 }

            ProfileStore.saveSystemSnapshot(
                context = context,
                gamePkg = gamePackage,
                minRr = origMinRr,
                peakRr = origPeakRr,
                winAnim = origWinAnim,
                transAnim = origTransAnim,
                durAnim = origDurAnim,
                wifiScan = origWifiScan,
                dnsMode = origDnsMode,
                dnsSpec = origDnsSpec,
                masterSync = origMasterSync,
                brightMode = origBrightMode,
                brightVal = origBrightVal
            )
        }

        // 2. Bekukan sinkronisasi latar belakang otomatis (berjalan walau tanpa Wi-Fi/ADB)
        if (freezeSync) {
            try {
                ContentResolver.setMasterSyncAutomatically(false)
            } catch (_: Throwable) {
            }
        }

        // 3. Kunci kecerahan layar anti-redup (berjalan walau tanpa Wi-Fi/ADB)
        if (lockBrightness && Settings.System.canWrite(context)) {
            try {
                val target255 = ((brightnessPercent.coerceIn(30, 100) / 100.0) * 255).toInt().coerceIn(40, 255)
                Settings.System.putInt(
                    context.contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                )
                Settings.System.putInt(
                    context.contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS,
                    target255
                )
            } catch (_: Throwable) {
            }
        }

        // 4. Eksekusi kunci CPU/GPU puncak, bypass suhu OS, matikan Wi-Fi scan & skala render 85%
        if (adbConnected) {
            val safeGamePkg = if (pkgRegex.matches(gamePackage)) gamePackage else ""
            val scaleFactor = when (renderScalePercent) {
                75 -> "0.75"
                85 -> "0.85"
                else -> "1.0"
            }

            val boostScript = buildString {
                append("cmd power set-fixed-performance-mode-enabled true; ")
                append("cmd thermalservice override-status 0; ")
                if (safeGamePkg.isNotEmpty()) {
                    append("cmd game mode performance $safeGamePkg; ")
                    append("cmd game set --mode performance --downscale $scaleFactor --fps 120 $safeGamePkg; ")
                }
                append("settings put system min_refresh_rate 120.0; ")
                append("settings put system peak_refresh_rate 120.0; ")
                append("settings put global window_animation_scale 0.0; ")
                append("settings put global transition_animation_scale 0.0; ")
                append("settings put global animator_duration_scale 0.0; ")
                if (disableWifiScan) {
                    append("settings put global wifi_scan_always_enabled 0; ")
                }
                if (useGamingDns) {
                    append("settings put global private_dns_mode hostname; ")
                    append("settings put global private_dns_specifier one.one.one.one; ")
                }
                append("setprop service.adb.tcp.port 5555; ")
            }
            LocalAdbEngine.runShellCommand(context, boostScript)

            val validBlocked = blockedPackages.filter { pkgRegex.matches(it) }
            if (validBlocked.isNotEmpty()) {
                val stopLoop = validBlocked.joinToString("; ") {
                    "am set-standby-bucket $it rare; am force-stop $it"
                }
                LocalAdbEngine.runShellCommand(context, stopLoop)
            }
        }

        ProfileStore.setExtremeApplied(context, true)
        return adbConnected
    }

    fun sweepBlockedApps(context: Context, blockedPackages: List<String>) {
        if (!LocalAdbEngine.testConnection(context)) return
        val validBlocked = blockedPackages.filter { pkgRegex.matches(it) }
        if (validBlocked.isNotEmpty()) {
            val stopLoop = validBlocked.joinToString("; ") { "am force-stop $it" }
            LocalAdbEngine.runShellCommand(context, stopLoop)
        }
    }

    fun restoreSystemDefaults(context: Context): Boolean {
        val snap = ProfileStore.getSnapshot(context)
        val snapActive = ProfileStore.isSnapshotActive(context)

        // 1. Pulihkan sinkronisasi otomatis bawaan
        try {
            val origSync = snap["masterSync"]?.toBooleanStrictOrNull() ?: true
            ContentResolver.setMasterSyncAutomatically(origSync)
        } catch (_: Throwable) {
        }

        // 2. Pulihkan kecerahan layar adaptif bawaan
        if (snapActive && Settings.System.canWrite(context)) {
            try {
                val origMode = snap["brightMode"]?.toIntOrNull() ?: 1
                val origVal = snap["brightVal"]?.toIntOrNull() ?: 128
                Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, origVal)
                Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, origMode)
            } catch (_: Throwable) {
            }
        }

        // 3. Reset kunci CPU/GPU, batas suhu OS, skala render 100%, Wi-Fi scan, 120Hz & animasi tanpa restart
        val adbOk = LocalAdbEngine.testConnection(context)
        if (adbOk) {
            val gamePkg = snap["gamePkg"]?.ifBlank { ProfileStore.getSelectedGame(context) } ?: ""
            val minRr = snap["minRr"] ?: "null"
            val peakRr = snap["peakRr"] ?: "null"
            val winAnim = snap["winAnim"] ?: "1.0"
            val transAnim = snap["transAnim"] ?: "1.0"
            val durAnim = snap["durAnim"] ?: "1.0"
            val wifiScan = snap["wifiScan"] ?: "1"
            val dnsMode = snap["dnsMode"] ?: "null"
            val dnsSpec = snap["dnsSpec"] ?: "null"

            val restoreScript = buildString {
                append("cmd thermalservice reset; ")
                append("cmd power set-fixed-performance-mode-enabled false; ")
                if (gamePkg.isNotEmpty() && pkgRegex.matches(gamePkg)) {
                    append("cmd game set --mode standard --downscale 1.0 $gamePkg; ")
                    append("cmd game mode standard $gamePkg; ")
                    append("cmd game reset $gamePkg; ")
                }
                if (minRr == "null" || minRr.isBlank()) {
                    append("settings delete system min_refresh_rate; ")
                } else {
                    append("settings put system min_refresh_rate $minRr; ")
                }
                if (peakRr == "null" || peakRr.isBlank()) {
                    append("settings delete system peak_refresh_rate; ")
                } else {
                    append("settings put system peak_refresh_rate $peakRr; ")
                }
                append("settings put global window_animation_scale ${winAnim.ifBlank { "1.0" }}; ")
                append("settings put global transition_animation_scale ${transAnim.ifBlank { "1.0" }}; ")
                append("settings put global animator_duration_scale ${durAnim.ifBlank { "1.0" }}; ")

                val safeWifiScan = if (wifiScan == "0") "0" else "1"
                append("settings put global wifi_scan_always_enabled $safeWifiScan; ")

                if (dnsMode == "null" || dnsMode.isBlank()) {
                    append("settings delete global private_dns_mode; ")
                } else {
                    append("settings put global private_dns_mode $dnsMode; ")
                }
                if (dnsSpec == "null" || dnsSpec.isBlank()) {
                    append("settings delete global private_dns_specifier; ")
                } else {
                    append("settings put global private_dns_specifier $dnsSpec; ")
                }
            }
            LocalAdbEngine.runShellCommand(context, restoreScript)
        }

        ProfileStore.clearSnapshot(context)
        return adbOk
    }
}
