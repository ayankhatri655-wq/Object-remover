package com.bgs.updater

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.security.MessageDigest

object ApkVerifier {

    sealed class VerificationResult {
        data class Valid(val versionName: String, val versionCode: Long) : VerificationResult()
        data class Invalid(val error: UpdateError) : VerificationResult()
    }

    @Suppress("DEPRECATION")
    fun verify(context: Context, apkFile: File): VerificationResult {
        if (!apkFile.exists() || apkFile.length() < 1024L) {
            return VerificationResult.Invalid(UpdateError.InvalidApk)
        }

        val pm = context.packageManager
        val archiveInfo: PackageInfo = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNATURES)
            }
        } catch (_: Exception) {
            null
        } ?: return VerificationResult.Invalid(UpdateError.InvalidApk)

        if (archiveInfo.packageName != context.packageName) {
            apkFile.delete()
            return VerificationResult.Invalid(UpdateError.PackageMismatch)
        }

        val apkVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archiveInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            archiveInfo.versionCode.toLong()
        }
        val currentVersionCode = VersionUtils.getInstalledVersionCode(context)
        if (apkVersionCode <= currentVersionCode) {
            apkFile.delete()
            return VerificationResult.Invalid(UpdateError.OlderOrSameVersion)
        }

        val installedHashes = getInstalledSignatureHashes(context)
        val apkHashes = getPackageSignatureHashes(archiveInfo)
        if (installedHashes.isEmpty() || apkHashes.isEmpty() || installedHashes.intersect(apkHashes).isEmpty()) {
            apkFile.delete()
            return VerificationResult.Invalid(UpdateError.SignatureMismatch)
        }

        return VerificationResult.Valid(archiveInfo.versionName ?: "Update", apkVersionCode)
    }

    @Suppress("DEPRECATION")
    private fun getInstalledSignatureHashes(context: Context): Set<String> {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
        }
        return getPackageSignatureHashes(info)
    }

    @Suppress("DEPRECATION")
    private fun getPackageSignatureHashes(info: PackageInfo): Set<String> {
        val sigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return emptySet()
            if (signingInfo.hasMultipleSigners()) signingInfo.apkContentsSigners
            else signingInfo.signingCertificateHistory
        } else {
            info.signatures
        } ?: return emptySet()

        val md = MessageDigest.getInstance("SHA-256")
        return sigs.map { sig ->
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }
}
