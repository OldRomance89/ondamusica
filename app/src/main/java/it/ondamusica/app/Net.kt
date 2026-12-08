package it.ondamusica.app

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URL
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

/** Risposta HTTP con codice diverso da 2xx. */
class HttpStatusException(val code: Int) : IOException("HTTP $code")

/** Controlli sugli indirizzi e sul testo che arriva da Internet. */
object Safety {
    private const val MAX_URL_LENGTH = 2048

    /** API e immagini: solo https, host presente, niente credenziali nell'URL. */
    fun isHttpsUrl(url: String?): Boolean {
        if (url.isNullOrBlank() || url.length > MAX_URL_LENGTH) return false
        return try {
            val uri = URI(url)
            uri.scheme?.lowercase(Locale.ROOT) == "https" && !uri.host.isNullOrBlank() && uri.rawUserInfo == null
        } catch (e: Exception) {
            false
        }
    }

    /** Toglie caratteri di controllo, comprime gli spazi e limita la lunghezza del testo mostrato. */
    fun cleanText(raw: String?, max: Int): String {
        if (raw.isNullOrEmpty()) return ""
        val sb = StringBuilder(minOf(raw.length, max + 16))
        var lastSpace = false
        for (ch in raw) {
            val c = if (Character.isISOControl(ch) || Character.isWhitespace(ch)) ' ' else ch
            if (c == ' ') {
                if (lastSpace) continue
                lastSpace = true
            } else {
                lastSpace = false
            }
            sb.append(c)
            if (sb.length > max + 8) break
        }
        val text = sb.toString().trim()
        return if (text.length <= max) text else text.take(max - 1).trimEnd() + "…"
    }
}

/** Client HTTPS minimo: niente cookie, limiti di dimensione, nessun redirect verso http. */
internal object Http {
    private val userAgent =
        "OndaMusica/${BuildConfig.VERSION_NAME} ( https://github.com/OldRomance89/ondamusica )"

    fun getText(url: String, maxBytes: Int): String =
        String(getBytes(url, maxBytes, "application/json"), Charsets.UTF_8)

    fun getBytes(url: String, maxBytes: Int, accept: String): ByteArray {
        if (!Safety.isHttpsUrl(url)) throw IOException("Solo connessioni HTTPS")
        val conn = URL(url).openConnection() as HttpsURLConnection
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.instanceFollowRedirects = true
            conn.useCaches = false
            conn.setRequestProperty("User-Agent", userAgent)
            conn.setRequestProperty("Accept", accept)

            val code = conn.responseCode
            if (code !in 200..299) throw HttpStatusException(code)
            if (!conn.url.protocol.equals("https", ignoreCase = true)) throw IOException("Redirect non sicuro")
            if (conn.contentLengthLong > maxBytes) throw IOException("Risposta troppo grande")

            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) throw IOException("Risposta troppo grande")
                    out.write(buffer, 0, n)
                }
                return out.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }

    fun enc(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")
}
