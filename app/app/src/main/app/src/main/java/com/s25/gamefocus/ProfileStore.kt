package com.s25.gamefocus

import android.content.Context

object ProfileStore {
    private const val PREF_NAME = "s25_game_focus_v5_prefs"

    private const val KEY_SELECTED_GAME = "selected_game_pkg"
    private const val KEY_BLOCK_ALL = "block_all_mode"
    private const val KEY_UNBLOCKED_PKGS = "unblocked_packages"
    private const val KEY_EXTREME_MODE = "extreme_mode"
    private const val KEY_RENDER_SCALE = "render_scale_percent"
    private const val KEY_DISABLE_WIFI_SCAN = "disable_wifi_scan"
    private const val KEY_GAMING_DNS = "gaming_dns"
    private const val KEY_SYNC_FREEZE = "sync_freeze"
    private const val KEY_AUTO_SWEEPER = "auto_sweeper"
    private const val KEY_BRIGHTNESS_LOCK = "brightness_lock"
    private const val KEY_BRIGHTNESS_LEVEL = "brightness_level"
    private const val KEY_DND_MODE = "dnd_mode"
    private const val KEY_AUTO_LAUNCH = "auto_launch"

    private const val KEY_EXTREME_APPLIED = "extreme_applied_state"
    private const val KEY_SNAP_ACTIVE = "snap_active"
    private const val KEY_SNAP_GAME_PKG = "snap_game_pkg"
    private const val KEY_SNAP_MIN_RR = "snap_min_rr"
    private const val KEY_SNAP_PEAK_RR = "snap_peak_rr"
    private const val KEY_SNAP_WIN_ANIM = "snap_win_anim"
    private const val KEY_SNAP_TRANS_ANIM = "snap_trans_anim"
    private const val KEY_SNAP_DUR_ANIM = "snap_dur_anim"
    private const val KEY_SNAP_WIFI_SCAN = "snap_wifi_scan"
    private const val KEY_SNAP_DNS_MODE = "snap_dns_mode"
    private const val KEY_SNAP_DNS_SPEC = "snap_dns_spec"
    private const val KEY_SNAP_MASTER_SYNC = "snap_master_sync"
    private const val KEY_SNAP_BRIGHT_MODE = "snap_bright_mode"
    private const val KEY_SNAP_BRIGHT_VAL = "snap_bright_val"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun getSelectedGame(context: Context): String =
        prefs(context).getString(KEY_SELECTED_GAME, "") ?: ""

    fun setSelectedGame(context: Context, packageName: String) {
        prefs(context).edit().putString(KEY_SELECTED_GAME, packageName).apply()
    }

    fun isBlockAll(context: Context): Boolean =
        prefs(context).getBoolean(KEY_BLOCK_ALL, true)

    fun setBlockAll(context: Context, blockAll: Boolean) {
        prefs(context).edit().putBoolean(KEY_BLOCK_ALL, blockAll).apply()
    }

    fun getUnblockedPackages(context: Context): MutableSet<String> {
        val raw = prefs(context).getStringSet(KEY_UNBLOCKED_PKGS, emptySet()) ?: emptySet()
        return HashSet(raw)
    }

    fun setUnblockedPackages(context: Context, packages: Set<String>) {
        prefs(context).edit().putStringSet(KEY_UNBLOCKED_PKGS, HashSet(packages)).apply()
    }

    fun pruneUninstalledPackages(context: Context, installedPackages: Set<String>) {
        val current = getUnblockedPackages(context)
        val filtered = current.filter { installedPackages.contains(it) }.toSet()
        if (filtered.size != current.size) {
            setUnblockedPackages(context, filtered)
        }
    }

    fun isExtremeMode(context: Context): Boolean =
        prefs(context).getBoolean(KEY_EXTREME_MODE, true)

    fun setExtremeMode(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_EXTREME_MODE, enabled).apply()
    }

    fun getRenderScale(context: Context): Int =
        prefs(context).getInt(KEY_RENDER_SCALE, 85)

    fun setRenderScale(context: Context, percent: Int) {
        prefs(context).edit().putInt(KEY_RENDER_SCALE, percent).apply()
    }

    fun isDisableWifiScan(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DISABLE_WIFI_SCAN, true)

    fun setDisableWifiScan(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DISABLE_WIFI_SCAN, enabled).apply()
    }

    fun isGamingDns(context: Context): Boolean =
        prefs(context).getBoolean(KEY_GAMING_DNS, true)

    fun setGamingDns(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_GAMING_DNS, enabled).apply()
    }

    fun isSyncFreeze(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SYNC_FREEZE, true)

    fun setSyncFreeze(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SYNC_FREEZE, enabled).apply()
    }

    fun isAutoSweeper(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_SWEEPER, true)

    fun setAutoSweeper(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_SWEEPER, enabled).apply()
    }

    fun isBrightnessLock(context: Context): Boolean =
        prefs(context).getBoolean(KEY_BRIGHTNESS_LOCK, true)

    fun setBrightnessLock(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_BRIGHTNESS_LOCK, enabled).apply()
    }

    fun getBrightnessLevel(context: Context): Int =
        prefs(context).getInt(KEY_BRIGHTNESS_LEVEL, 85)

    fun setBrightnessLevel(context: Context, percent: Int) {
        prefs(context).edit().putInt(KEY_BRIGHTNESS_LEVEL, percent.coerceIn(30, 100)).apply()
    }

    fun isDndMode(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DND_MODE, false)

    fun setDndMode(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DND_MODE, enabled).apply()
    }

    fun isAutoLaunch(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_LAUNCH, true)

    fun setAutoLaunch(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_LAUNCH, enabled).apply()
    }

    fun isExtremeApplied(context: Context): Boolean =
        prefs(context).getBoolean(KEY_EXTREME_APPLIED, false)

    fun setExtremeApplied(context: Context, applied: Boolean) {
        prefs(context).edit().putBoolean(KEY_EXTREME_APPLIED, applied).apply()
    }

    fun isSnapshotActive(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SNAP_ACTIVE, false)

    fun saveSystemSnapshot(
        context: Context,
        gamePkg: String,
        minRr: String,
        peakRr: String,
        winAnim: String,
        transAnim: String,
        durAnim: String,
        wifiScan: String,
        dnsMode: String,
        dnsSpec: String,
        masterSync: Boolean,
        brightMode: Int,
        brightVal: Int
    ) {
        prefs(context).edit()
            .putBoolean(KEY_SNAP_ACTIVE, true)
            .putString(KEY_SNAP_GAME_PKG, gamePkg)
            .putString(KEY_SNAP_MIN_RR, minRr)
            .putString(KEY_SNAP_PEAK_RR, peakRr)
            .putString(KEY_SNAP_WIN_ANIM, winAnim)
            .putString(KEY_SNAP_TRANS_ANIM, transAnim)
            .putString(KEY_SNAP_DUR_ANIM, durAnim)
            .putString(KEY_SNAP_WIFI_SCAN, wifiScan)
            .putString(KEY_SNAP_DNS_MODE, dnsMode)
            .putString(KEY_SNAP_DNS_SPEC, dnsSpec)
            .putBoolean(KEY_SNAP_MASTER_SYNC, masterSync)
            .putInt(KEY_SNAP_BRIGHT_MODE, brightMode)
            .putInt(KEY_SNAP_BRIGHT_VAL, brightVal)
            .apply()
    }

    fun getSnapshot(context: Context): Map<String, String> {
        val p = prefs(context)
        return mapOf(
            "gamePkg" to (p.getString(KEY_SNAP_GAME_PKG, "") ?: ""),
            "minRr" to (p.getString(KEY_SNAP_MIN_RR, "null") ?: "null"),
            "peakRr" to (p.getString(KEY_SNAP_PEAK_RR, "null") ?: "null"),
            "winAnim" to (p.getString(KEY_SNAP_WIN_ANIM, "1.0") ?: "1.0"),
            "transAnim" to (p.getString(KEY_SNAP_TRANS_ANIM, "1.0") ?: "1.0"),
            "durAnim" to (p.getString(KEY_SNAP_DUR_ANIM, "1.0") ?: "1.0"),
            "wifiScan" to (p.getString(KEY_SNAP_WIFI_SCAN, "1") ?: "1"),
            "dnsMode" to (p.getString(KEY_SNAP_DNS_MODE, "null") ?: "null"),
            "dnsSpec" to (p.getString(KEY_SNAP_DNS_SPEC, "null") ?: "null"),
            "masterSync" to p.getBoolean(KEY_SNAP_MASTER_SYNC, true).toString(),
            "brightMode" to p.getInt(KEY_SNAP_BRIGHT_MODE, 1).toString(),
            "brightVal" to p.getInt(KEY_SNAP_BRIGHT_VAL, 128).toString()
        )
    }

    fun clearSnapshot(context: Context) {
        prefs(context).edit()
            .putBoolean(KEY_SNAP_ACTIVE, false)
            .putBoolean(KEY_EXTREME_APPLIED, false)
            .apply()
    }
}
