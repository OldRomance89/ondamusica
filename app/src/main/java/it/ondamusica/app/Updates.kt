package it.ondamusica.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Aggiornamenti dalle release pubbliche di GitHub.
 *
 * Sicurezza:
 * - solo HTTPS e solo file della release di questo repository;
 * - il file scaricato deve corrispondere allo SHA-256 pubblicato nella release;
 * - prima dell'installazione si verifica che l'APK sia firmato con la stessa chiave dell'app
 *   installata (Android lo verifica comunque: un APK firmato da altri non può aggiornarla).
 */
object Updates {
    private const val REPO = "OldRomance89/ondamusica"
    private const val API_LATEST = "https://api.github.com/repos/$REPO/releases/latest"
    private const val DOWNLOAD_PREFIX = "https://github.com/$REPO/releases/download/"
    private const val MAX_APK_BYTES = 150 * 1024 * 1024
    private val VERSION_RE = Regex("^v?(\\d{1,4})\\.(\\d{1,4})\\.(\\d{1,4})$")

    data class Release(val version: String, val notes: String, val apkName: String, val apkUrl: String, val sumsUrl: String?)

    /** Ultima release pubblicata, oppure null se non ce n'è una valida. */
    suspend fun latest(): Release? = withContext(Dispatchers.IO) {
        val json = JSONObject(Http.getText(API_LATEST, 1024 * 1024))
        val tag = json.optString("tag_name")
        if (!VERSION_RE.matches(tag) || json.optBoolean("draft") || json.optBoolean("prerelease")) return@withContext null
        val assets = json.optJSONArray("assets") ?: return@withContext null
        var apk: Pair<String, String>? = null
        var sums: String? = null
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            val name = a.optString("name")
            val url = a.optString("browser_download_url")
            if (!url.startsWith(DOWNLOAD_PREFIX) || !Safety.isHttpsUrl(url)) continue
            when {
                name.endsWith(".apk") && apk == null -> apk = name to url
                name == "SHA256SUMS.txt" -> sums = url
            }
        }
        val (apkName, apkUrl) = apk ?: return@withContext null
        Release(tag.removePrefix("v"), Safety.cleanText(json.optString("body"), 800), apkName, apkUrl, sums)
    }

    /** true se [remote] è più recente di [local] (formato x.y.z). */
    fun isNewer(remote: String, local: String): Boolean {
        val r = parse(remote) ?: return false
        val l = parse(local) ?: return true
        for (i in 0..2) if (r[i] != l[i]) return r[i] > l[i]
        return false
    }

    private fun parse(v: String): List<Int>? =
        VERSION_RE.find(v.trim())?.groupValues?.drop(1)?.map { it.toInt() }

    /** Scarica e verifica l'APK. Lancia un'eccezione con un messaggio leggibile se qualcosa non torna. */
    suspend fun download(context: Context, release: Release): File = withContext(Dispatchers.IO) {
        val expected = release.sumsUrl?.let { url ->
            Http.getText(url, 64 * 1024).lineSequence()
                .map { it.trim().split(Regex("\\s+")) }
                .firstOrNull { it.size >= 2 && it.last().removePrefix("*") == release.apkName }
                ?.first()?.lowercase()
        } ?: throw IOException("La release non contiene il codice di controllo (SHA-256) dell'APK")

        val bytes = Http.getBytes(release.apkUrl, MAX_APK_BYTES, "application/octet-stream")
        val actual = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        if (actual != expected) throw IOException("Il file scaricato non corrisponde a quello pubblicato")

        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, "OndaMusica-update.apk")
        file.writeBytes(bytes)

        if (!sameSigner(context, file)) {
            file.delete()
            throw IOException("L'aggiornamento non è firmato con la chiave di Onda Musica")
        }
        file
    }

    /** Confronta il certificato dell'APK scaricato con quello dell'app installata. */
    @Suppress("DEPRECATION")
    private fun sameSigner(context: Context, apk: File): Boolean {
        val pm = context.packageManager
        return if (Build.VERSION.SDK_INT >= 28) {
            val flags = PackageManager.GET_SIGNING_CERTIFICATES
            val archive = pm.getPackageArchiveInfo(apk.path, flags) ?: return false
            if (archive.packageName != context.packageName) return false
            val mine = pm.getPackageInfo(context.packageName, flags)
            val a = archive.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet()
            val b = mine.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet()
            // Se il sistema non espone i certificati dell'archivio, decide comunque l'installer di Android
            a == null || b == null || a == b
        } else {
            val flags = PackageManager.GET_SIGNATURES
            val archive: PackageInfo = pm.getPackageArchiveInfo(apk.path, flags) ?: return false
            if (archive.packageName != context.packageName) return false
            val mine = pm.getPackageInfo(context.packageName, flags)
            val a = archive.signatures?.map { it.toCharsString() }?.toSet()
            val b = mine.signatures?.map { it.toCharsString() }?.toSet()
            a == null || b == null || a == b
        }
    }

    /**
     * Avvia l'installazione. Restituisce false se prima serve il permesso
     * "installa app sconosciute" (in quel caso apre le impostazioni giuste, se esistono).
     */
    fun install(activity: Activity, apk: File): Boolean {
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            try {
                activity.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
                )
            } catch (e: ActivityNotFoundException) {
                // Nessuna schermata per il permesso su questo dispositivo
            }
            return false
        }
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.updates", apk)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        activity.startActivity(intent)
        return true
    }
}
