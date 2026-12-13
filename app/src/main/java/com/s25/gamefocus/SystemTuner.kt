package com.s25.gamefocus

import android.content.Context
import android.provider.Settings

object SystemTuner {

    private val pkgRegex = Regex("^[a-zA-Z0-9._]+$")

    fun applyPerformanceAndDisplay(
        context: Context,
        gamePackage: String,
        blockedPackages: List<String>,
        useExtremeAdb: Boolean,
        lockBrightness: Boolean,
        brightnessPercent: Int
    ): Boolean {
        val adbConnected = if (useExtremeAdb) LocalAdbEngine.testConnection(context) else false

        // 1. Simpan kondisi asli sistem sebelum diubah (Fail-Safe Snapshot)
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
                brightMode = origBrightMode,
                brightVal = origBrightVal
            )
        }

        // 2. Kunci Kecerahan Layar Anti-Redup (Native Android - Jalan Walau Tanpa Wi-Fi)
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

        // 3. Eksekusi Extreme Unthrottled Engine via Built-in Wireless ADB
        if (adbConnected) {
            val safeGamePkg = if (pkgRegex.matches(gamePackage)) gamePackage else ""
            val boostScript = buildString {
                append("cmd power set-fixed-performance-mode-enabled true; ")
                append("cmd thermalservice override-status 0; ")
                if (safeGamePkg.isNotEmpty()) {
                    append("cmd game mode performance $safeGamePkg; ")
                }
                append("settings put system min_refresh_rate 120.0; ")
                append("settings put system peak_refresh_rate 120.0; ")
                append("settings put global window_animation_scale 0.0; ")
                append("settings put global transition_animation_scale 0.0; ")
                append("settings put global animator_duration_scale 0.0; ")
                append("setprop service.adb.tcp.port 5555; ")
            }
            LocalAdbEngine.runShellCommand(context, boostScript)

            val validBlocked = blockedPackages.filter { pkgRegex.matches(it) }
            if (validBlocked.isNotEmpty()) {
                val stopLoop = validBlocked.joinToString("; ") { "am force-stop $it" }
                LocalAdbEngine.runShellCommand(context, stopLoop)
            }
        }

        return adbConnected
    }

    fun restoreSystemDefaults(context: Context) {
        val snap = ProfileStore.getSnapshot(context)

        // 1. Pulihkan kecerahan layar adaptif bawaan
        if (ProfileStore.isSnapshotActive(context) && Settings.System.canWrite(context)) {
            try {
                val origMode = snap["brightMode"]?.toIntOrNull() ?: 1
                val origVal = snap["brightVal"]?.toIntOrNull() ?: 128
                Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, origVal)
                Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, origMode)
            } catch (_: Throwable) {
            }
        }

        // 2. Pulihkan thermal throttling, CPU/GPU clock, 120Hz adaptif & animasi via ADB internal
        if (LocalAdbEngine.testConnection(context)) {
            val gamePkg = snap["gamePkg"] ?: ""
            val minRr = snap["minRr"] ?: "null"
            val peakRr = snap["peakRr"] ?: "null"
            val winAnim = snap["winAnim"] ?: "1.0"
            val transAnim = snap["transAnim"] ?: "1.0"
            val durAnim = snap["durAnim"] ?: "1.0"

            val restoreScript = buildString {
                append("cmd thermalservice reset; ")
                append("cmd power set-fixed-performance-mode-enabled false; ")
                if (gamePkg.isNotEmpty() && pkgRegex.matches(gamePkg)) {
                    append("cmd game mode standard $gamePkg; ")
                }
                if (ProfileStore.isSnapshotActive(context)) {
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
                }
            }
            LocalAdbEngine.runShellCommand(context, restoreScript)
        }

        ProfileStore.clearSnapshot(context)
    }
}
