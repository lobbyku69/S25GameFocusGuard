package com.s25.gamefocus

import android.content.Context
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader

object SystemTuner {

    private val pkgRegex = Regex("^[a-zA-Z0-9._]+$")

    fun isShizukuReady(): Boolean {
        return try {
            Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun isShizukuBinderAlive(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    private fun runShell(command: String): String {
        if (!isShizukuReady()) return ""
        return try {
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }

            val process = method.invoke(
                null,
                arrayOf("sh", "-c", command),
                null,
                null
            ) as Process

            val output = BufferedReader(InputStreamReader(process.inputStream)).use {
                it.readText().trim()
            }
            process.waitFor()
            process.destroy()
            output
        } catch (_: Throwable) {
            ""
        }
    }

    fun applyExtremePerformance(
        context: Context,
        gamePackage: String,
        blockedPackages: List<String>
    ): Boolean {
        if (!isShizukuReady()) return false

        // 1. Simpan kondisi asli sistem sebelum ditimpa (Fail-Safe Snapshot)
        if (!ProfileStore.isSnapshotActive(context)) {
            val origMinRr = runShell("settings get system min_refresh_rate").ifBlank { "null" }
            val origPeakRr = runShell("settings get system peak_refresh_rate").ifBlank { "null" }
            val origWinAnim = runShell("settings get global window_animation_scale").ifBlank { "1.0" }
            val origTransAnim = runShell("settings get global transition_animation_scale").ifBlank { "1.0" }
            val origDurAnim = runShell("settings get global animator_duration_scale").ifBlank { "1.0" }

            ProfileStore.saveSystemSnapshot(
                context = context,
                gamePkg = gamePackage,
                minRr = origMinRr,
                peakRr = origPeakRr,
                winAnim = origWinAnim,
                transAnim = origTransAnim,
                durAnim = origDurAnim
            )
        }

        // 2. Kunci CPU/GPU Puncak, Bypass Pembatasan Suhu OS, Kunci 120Hz & Nol Animasi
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
        }
        runShell(boostScript)

        // 3. Hentikan paksa aplikasi latar belakang yang diblokir
        val validBlocked = blockedPackages.filter { pkgRegex.matches(it) }
        if (validBlocked.isNotEmpty()) {
            val stopLoop = validBlocked.joinToString("; ") { "am force-stop $it" }
            runShell(stopLoop)
        }

        return true
    }

    fun restoreSystemDefaults(context: Context) {
        if (!isShizukuReady()) return

        val snap = ProfileStore.getSnapshot(context)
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

                val safeWin = if (winAnim == "null" || winAnim.isBlank()) "1.0" else winAnim
                val safeTrans = if (transAnim == "null" || transAnim.isBlank()) "1.0" else transAnim
                val safeDur = if (durAnim == "null" || durAnim.isBlank()) "1.0" else durAnim

                append("settings put global window_animation_scale $safeWin; ")
                append("settings put global transition_animation_scale $safeTrans; ")
                append("settings put global animator_duration_scale $safeDur; ")
            }
        }

        runShell(restoreScript)
        ProfileStore.clearSnapshot(context)
    }
}
