package com.bgs.updater

import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build

object VersionUtils {

    fun getInstalledVersionName(context: Context): String {
        return try {
            val info = getPackageInfoCompat(context)
            info.versionName ?: "1.0.0"
        } catch (_: Exception) {
            "1.0.0"
        }
    }

    fun getInstalledVersionCode(context: Context): Long {
        return try {
            val info = getPackageInfoCompat(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
        } catch (_: Exception) {
            1L
        }
    }

    @Suppress("DEPRECATION")
    private fun getPackageInfoCompat(context: Context): PackageInfo {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                android.content.pm.PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
    }

    fun normalizeVersion(raw: String): String {
        return raw.trim().removePrefix("v").removePrefix("V")
    }

    fun isRemoteNewer(installedVersion: String, remoteVersion: String): Boolean {
        val local = parseSemver(installedVersion)
        val remote = parseSemver(remoteVersion)
        if (local.isEmpty() || remote.isEmpty()) return false
        val maxLen = maxOf(local.size, remote.size)
        for (i in 0 until maxLen) {
            val l = local.getOrElse(i) { 0 }
            val r = remote.getOrElse(i) { 0 }
            if (r > l) return true
            if (r < l) return false
        }
        return false
    }

    private fun parseSemver(version: String): List<Int> {
        return normalizeVersion(version)
            .split(Regex("[^0-9]+"))
            .filter { it.isNotEmpty() }
            .mapNotNull { it.toIntOrNull() }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 KB"
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1.0) String.format("%.1f MB", mb)
        else String.format("%d KB", (bytes / 1024.0).toLong().coerceAtLeast(1L))
    }

    fun formatSpeed(bps: Long): String {
        if (bps <= 0L) return "Connecting..."
        val mbps = bps / (1024.0 * 1024.0)
        return if (mbps >= 1.0) String.format("%.1f MB/s", mbps)
        else String.format("%d KB/s", (bps / 1024.0).toLong().coerceAtLeast(1L))
    }
}
