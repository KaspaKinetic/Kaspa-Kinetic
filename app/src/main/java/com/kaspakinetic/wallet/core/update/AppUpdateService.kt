package com.kaspakinetic.wallet.core.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Signed outer envelope matching Kaspire's release manifest format:
 * `payload` is Base64-encoded UTF-8 JSON of [SignedUpdateManifest];
 * `signature` is Base64-encoded 64-byte raw Ed25519 signature over the decoded payload bytes.
 */
@Serializable
data class SignedUpdateEnvelope(
    val payload: String = "",
    val signature: String = "",
)

@Serializable
data class SignedUpdateManifest(
    val version: String,
    val build: Int,
    val minimumBuild: Int = 1,
    val packageName: String = AppUpdateService.EXPECTED_PACKAGE_NAME,
    val critical: Boolean = false,
    val publishedAt: String,
    val apkUrl: String,
    val sha256: String,
    val sizeBytes: Long = 0L,
    val releaseNotesUrl: String,
    val releaseNotes: String = "",
)

data class VerifiedUpdateEvaluation(
    val manifest: SignedUpdateManifest,
    val publishedAtMs: Long,
    val isUpdateAvailable: Boolean,
)

enum class ApkInstallStage {
    IDLE,
    DOWNLOADING,
    VERIFYING,
    PERMISSION_REQUIRED,
    INSTALLER_OPENED,
    FAILED,
}

data class AppUpdateUiState(
    val checking: Boolean = false,
    val availableUpdate: SignedUpdateManifest? = null,
    val latestVerifiedVersion: String? = null,
    val lastCheckedAtMs: Long? = null,
    val statusError: String? = null,
    val installStage: ApkInstallStage = ApkInstallStage.IDLE,
    val downloadProgress: Float? = null,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val downloadedApkPath: String? = null,
    val installError: String? = null,
)

/**
 * Kaspire-style cryptographically signed in-app update verifier & installer for Kaspa Kinetic.
 *
 * Security invariants:
 * 1. Every update manifest MUST carry a valid Ed25519 signature over the raw UTF-8 JSON payload
 *    bytes verified against [EMBEDDED_ED25519_PUBLIC_KEY_HEX].
 * 2. Both `apkUrl` and `releaseNotesUrl` are strictly pinned to Kaspa Kinetic's official GitHub
 *    releases namespace (`https://github.com/KaspaKinetic/Kaspa-Kinetic/releases/...`).
 * 3. Monotonic anti-rollback check rejects manifests older than a previously verified signed build.
 * 4. Downloaded APKs are strictly SHA-256 verified against the signed manifest BEFORE opening
 *    Android's package installer via FileProvider; mismatched files are deleted immediately.
 * 5. Automatic startup checks are strictly suppressed when `KAS Only Privacy Mode` is enabled.
 */
object AppUpdateService {

    const val EXPECTED_PACKAGE_NAME = "com.kaspakinetic.wallet"
    const val OFFICIAL_REPO_URL = "https://github.com/KaspaKinetic/Kaspa-Kinetic"
    const val OFFICIAL_RELEASES_BASE = "https://github.com/KaspaKinetic/Kaspa-Kinetic/releases"
    const val OFFICIAL_MANIFEST_URL =
        "https://github.com/KaspaKinetic/Kaspa-Kinetic/releases/latest/download/update-manifest.json"

    /**
     * Embedded 32-byte raw Ed25519 public key corresponding to the offline release signing key
     * stored outside the repository & `/public` export.
     */
    const val EMBEDDED_ED25519_PUBLIC_KEY_HEX =
        "4e3c66d2d6315fa3cde64c0766a3475b9336bf10b9e169f46a3d6e5d2afe84e5"

    private const val MAX_MANIFEST_BYTES = 32 * 1024
    private const val MAX_PAYLOAD_BYTES = 16 * 1024
    private const val MAX_APK_BYTES = 256L * 1024L * 1024L
    private val SEMVER_REGEX = Regex("^(\\d+)\\.(\\d+)\\.(\\d+)(?:-([0-9A-Za-z.-]+))?$")
    private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun shouldRunAutomaticStartupCheck(
        automaticChecksEnabled: Boolean,
        privacyKasOnly: Boolean,
    ): Boolean = automaticChecksEnabled && !privacyKasOnly

    fun verifyEd25519Signature(
        payloadBytes: ByteArray,
        signatureBytes: ByteArray,
        publicKeyBytes: ByteArray = hexToBytes(EMBEDDED_ED25519_PUBLIC_KEY_HEX),
    ): Boolean {
        if (publicKeyBytes.size != 32 || signatureBytes.size != 64 || payloadBytes.isEmpty()) {
            return false
        }
        return runCatching {
            val signer = Ed25519Signer()
            signer.init(false, Ed25519PublicKeyParameters(publicKeyBytes, 0))
            signer.update(payloadBytes, 0, payloadBytes.size)
            signer.verifySignature(signatureBytes)
        }.getOrDefault(false)
    }

    /**
     * Verifies the Ed25519 signature, validates all manifest fields and pinned GitHub release URLs,
     * checks anti-rollback bounds, and determines whether the release is newer than the installed
     * version/build.
     */
    fun verifyAndEvaluateManifestJson(
        rawEnvelopeJson: String,
        installedVersion: String,
        installedBuild: Int,
        highestSignedBuild: Int = 0,
        highestSignedPublishedAtMs: Long = 0L,
        publicKeyHex: String = EMBEDDED_ED25519_PUBLIC_KEY_HEX,
    ): Result<VerifiedUpdateEvaluation> = runCatching {
        val rawBytes = rawEnvelopeJson.toByteArray(Charsets.UTF_8)
        require(rawBytes.size <= MAX_MANIFEST_BYTES) { "Update manifest is too large." }

        val envelope = json.decodeFromString(SignedUpdateEnvelope.serializer(), rawEnvelopeJson)
        require(envelope.payload.isNotBlank() && envelope.signature.isNotBlank()) {
            "The update manifest is incomplete."
        }

        val payloadBytes = runCatching { Base64.getDecoder().decode(envelope.payload.trim()) }
            .getOrElse { throw IllegalArgumentException("Invalid base64 update payload.") }
        require(payloadBytes.isNotEmpty() && payloadBytes.size <= MAX_PAYLOAD_BYTES) {
            "The signed update payload size is invalid."
        }

        val signatureBytes = runCatching { Base64.getDecoder().decode(envelope.signature.trim()) }
            .getOrElse { throw IllegalArgumentException("Invalid base64 update signature.") }
        val pubKeyBytes = hexToBytes(publicKeyHex)
        require(verifyEd25519Signature(payloadBytes, signatureBytes, pubKeyBytes)) {
            "The update manifest signature is invalid."
        }

        val manifest = json.decodeFromString(
            SignedUpdateManifest.serializer(),
            payloadBytes.toString(Charsets.UTF_8),
        )
        validateManifestFields(manifest)

        val publishedMs = parseIso8601UtcMs(manifest.publishedAt)
            ?: throw IllegalArgumentException("Invalid release publication timestamp.")

        if (highestSignedBuild > 0 && manifest.build < highestSignedBuild) {
            throw IllegalStateException("The signed update manifest is older than a previously verified release.")
        }
        if (highestSignedBuild > 0 && manifest.build == highestSignedBuild && publishedMs < highestSignedPublishedAtMs) {
            throw IllegalStateException("The signed update manifest publication time moved backwards.")
        }

        val semverCmp = compareSemver(manifest.version, installedVersion)
        val isNewer = when {
            semverCmp > 0 -> true
            semverCmp == 0 -> manifest.build > installedBuild
            else -> false
        }

        VerifiedUpdateEvaluation(
            manifest = manifest,
            publishedAtMs = publishedMs,
            isUpdateAvailable = isNewer,
        )
    }

    private fun validateManifestFields(m: SignedUpdateManifest) {
        val cleanVersion = m.version.trim()
        require(SEMVER_REGEX.matches(cleanVersion)) { "Manifest version is invalid." }
        require(m.packageName.trim() == EXPECTED_PACKAGE_NAME) {
            "Manifest package name does not match Kaspa Kinetic."
        }
        require(m.build > 0 && m.minimumBuild > 0 && m.minimumBuild <= m.build) {
            "Manifest build metadata is invalid."
        }
        require(SHA256_REGEX.matches(m.sha256.lowercase(Locale.ROOT))) {
            "Manifest SHA-256 checksum is invalid."
        }
        if (m.sizeBytes != 0L) {
            require(m.sizeBytes in 1024L..MAX_APK_BYTES) { "Manifest APK size is out of bounds." }
        }
        // Strictly pin download & notes URLs to official KaspaKinetic GitHub releases with zero query/fragment tricks
        val apkPrefix = "$OFFICIAL_RELEASES_BASE/download/v$cleanVersion/"
        val notesExpected = "$OFFICIAL_RELEASES_BASE/tag/v$cleanVersion"
        require(
            m.apkUrl.startsWith(apkPrefix) &&
                m.apkUrl.endsWith(".apk") &&
                !m.apkUrl.contains("?") &&
                !m.apkUrl.contains("#") &&
                !m.apkUrl.contains(".."),
        ) { "Manifest APK download URL is not from the official Kaspa Kinetic release tag." }
        require(m.releaseNotesUrl == notesExpected) {
            "Manifest release notes URL does not match the official Kaspa Kinetic release tag."
        }
    }

    /**
     * Semantic version comparator supporting pre-release suffixes (`1.0.0-rc1 < 1.0.0 < 1.0.1`).
     */
    fun compareSemver(aRaw: String, bRaw: String): Int {
        val a = aRaw.trim().removePrefix("v")
        val b = bRaw.trim().removePrefix("v")
        val ma = SEMVER_REGEX.matchEntire(a)
        val mb = SEMVER_REGEX.matchEntire(b)
        if (ma == null || mb == null) return a.compareTo(b)
        for (i in 1..3) {
            val diff = ma.groupValues[i].toInt().compareTo(mb.groupValues[i].toInt())
            if (diff != 0) return diff
        }
        val preA = ma.groupValues[4]
        val preB = mb.groupValues[4]
        return when {
            preA.isEmpty() && preB.isEmpty() -> 0
            preA.isEmpty() -> 1 // stable > pre-release (1.0.0 > 1.0.0-rc1)
            preB.isEmpty() -> -1 // pre-release < stable
            else -> preA.compareTo(preB, ignoreCase = true)
        }
    }

    fun parseIso8601UtcMs(iso: String): Long? {
        val trimmed = iso.trim()
        val formats = listOf("yyyy-MM-dd'T'HH:mm:ss'Z'", "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
        for (pattern in formats) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                    isLenient = false
                }.parse(trimmed)?.time
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    fun formatLastCheckedTimestamp(timestampMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        return fmt.format(Date(timestampMs))
    }

    suspend fun fetchAndVerifyLatestManifest(
        installedVersion: String,
        installedBuild: Int,
        highestSignedBuild: Int,
        highestSignedPublishedAtMs: Long,
        manifestUrl: String = OFFICIAL_MANIFEST_URL,
    ): Result<VerifiedUpdateEvaluation> = withContext(Dispatchers.IO) {
        runCatching {
            val cacheBustUrl = "$manifestUrl?check=${System.currentTimeMillis()}"
            val req = Request.Builder()
                .url(cacheBustUrl)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-cache, no-store, max-age=0")
                .header("Pragma", "no-cache")
                .header("User-Agent", "KaspaKinetic/$installedVersion")
                .build()
            val body = httpClient.newCall(req).execute().use { resp ->
                if (resp.code == 404) {
                    throw IllegalStateException("No signed update manifest is published yet for this release channel.")
                }
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Update server returned HTTP ${resp.code}.")
                }
                val bytes = resp.body?.bytes() ?: throw IllegalStateException("Empty update manifest response.")
                if (bytes.size > MAX_MANIFEST_BYTES) {
                    throw IllegalStateException("Update manifest exceeds maximum allowed size.")
                }
                bytes.toString(Charsets.UTF_8)
            }
            verifyAndEvaluateManifestJson(
                rawEnvelopeJson = body,
                installedVersion = installedVersion,
                installedBuild = installedBuild,
                highestSignedBuild = highestSignedBuild,
                highestSignedPublishedAtMs = highestSignedPublishedAtMs,
            ).getOrThrow()
        }
    }

    /**
     * Downloads the release APK into app-private `cacheDir/updates/`, streams progress, and
     * strictly verifies the SHA-256 digest matches [manifest.sha256] before returning the file.
     */
    suspend fun downloadAndVerifyApk(
        context: Context,
        manifest: SignedUpdateManifest,
        installedVersionCode: Int,
        onProgress: (Float?, Long, Long) -> Unit,
        onVerifying: () -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            validateManifestFields(manifest)
            require(manifest.packageName.trim() == context.packageName) {
                "Release package ID does not match installed application."
            }
            require(manifest.build > installedVersionCode) {
                "Release version code (${manifest.build}) is not newer than installed build ($installedVersionCode)."
            }
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            // Clean any older cached APKs
            updatesDir.listFiles()?.forEach { old -> runCatching { old.delete() } }

            val safeName = "Kaspa-Kinetic-v${manifest.version}.apk"
            val tmpFile = File(updatesDir, "$safeName.part")
            val finalFile = File(updatesDir, safeName)
            if (tmpFile.exists()) tmpFile.delete()
            if (finalFile.exists()) finalFile.delete()

            val req = Request.Builder()
                .url(manifest.apkUrl)
                .header("User-Agent", "KaspaKinetic-Updater/1.0")
                .build()

            try {
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("Could not download release APK (HTTP ${resp.code}).")
                    }
                    val body = resp.body ?: throw IllegalStateException("Empty APK download stream.")
                    val contentLength = body.contentLength().takeIf { it > 0L } ?: manifest.sizeBytes
                    if (contentLength > MAX_APK_BYTES) {
                        throw IllegalStateException("Release APK exceeds safety size limit.")
                    }

                    val digest = MessageDigest.getInstance("SHA-256")
                    var received = 0L
                    var lastEmit = 0L
                    onProgress(if (contentLength > 0L) 0f else null, 0L, contentLength)
                    body.byteStream().use { input ->
                        FileOutputStream(tmpFile).use { out ->
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                coroutineContext.ensureActive()
                                val read = input.read(buf)
                                if (read < 0) break
                                received += read
                                if (received > MAX_APK_BYTES) {
                                    throw IllegalStateException("APK download exceeded maximum allowed size.")
                                }
                                out.write(buf, 0, read)
                                digest.update(buf, 0, read)
                                val now = System.currentTimeMillis()
                                if (now - lastEmit >= 100L) {
                                    lastEmit = now
                                    onProgress(
                                        if (contentLength > 0L) (received.toFloat() / contentLength.toFloat()).coerceIn(0f, 1f) else null,
                                        received,
                                        contentLength,
                                    )
                                }
                            }
                            out.fd.sync()
                        }
                    }

                    onProgress(1f, received, contentLength.takeIf { it > 0L } ?: received)
                    onVerifying()
                    val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actualSha256.equals(manifest.sha256, ignoreCase = true)) {
                        tmpFile.delete()
                        throw SecurityException("APK SHA-256 verification failed. File deleted for your safety.")
                    }
                    // Verify downloaded APK archive packageName & versionCode match manifest and upgrade cleanly
                    val archiveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        context.packageManager.getPackageArchiveInfo(
                            tmpFile.absolutePath,
                            PackageManager.PackageInfoFlags.of(0L),
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        context.packageManager.getPackageArchiveInfo(tmpFile.absolutePath, 0)
                    }
                    if (archiveInfo == null) {
                        tmpFile.delete()
                        throw SecurityException("Downloaded APK package metadata could not be verified. File deleted for your safety.")
                    }
                    if (archiveInfo.packageName != context.packageName) {
                        tmpFile.delete()
                        throw SecurityException("Downloaded APK package name mismatch. File deleted for your safety.")
                    }
                    val apkVersionCode = PackageInfoCompat.getLongVersionCode(archiveInfo)
                    if (apkVersionCode <= installedVersionCode.toLong()) {
                        tmpFile.delete()
                        throw SecurityException("Downloaded APK version code ($apkVersionCode) is not newer than installed build. File deleted.")
                    }
                }
                if (!tmpFile.renameTo(finalFile)) {
                    tmpFile.copyTo(finalFile, overwrite = true)
                    tmpFile.delete()
                }
                finalFile
            } catch (t: Throwable) {
                runCatching { tmpFile.delete() }
                runCatching { finalFile.delete() }
                throw t
            }
        }
    }

    /**
     * Launches Android's package installer for a previously SHA-256-verified APK file, or opens
     * Android's "Install unknown apps" permission settings screen if not yet granted.
     *
     * @return [ApkInstallStage.INSTALLER_OPENED] or [ApkInstallStage.PERMISSION_REQUIRED]
     */
    fun launchVerifiedApkInstaller(context: Context, apkFile: File): ApkInstallStage {
        if (!apkFile.exists()) {
            throw IllegalStateException("Verified APK file is no longer present. Please download again.")
        }
        if (!context.packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(permIntent)
            return ApkInstallStage.PERMISSION_REQUIRED
        }
        val contentUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile,
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
        return ApkInstallStage.INSTALLER_OPENED
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Invalid hex length" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}
