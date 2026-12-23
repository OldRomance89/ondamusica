package it.ondamusica.app

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** Impostazioni e piccoli dati dell'app, salvati solo sul telefono. */
class Prefs(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences("onda_musica", Context.MODE_PRIVATE)

    private fun bool(key: String, def: Boolean) = prefs.getBoolean(key, def)
    private fun put(key: String, value: Boolean) = prefs.edit().putBoolean(key, value).apply()

    /** Indietro o chiusura dalle app recenti: la musica si ferma. */
    var stopOnClose: Boolean
        get() = bool(KEY_STOP_ON_CLOSE, true)
        set(v) = put(KEY_STOP_ON_CLOSE, v)

    /** Tasto Home e schermo spento: la musica continua. */
    var continueOnHome: Boolean
        get() = bool(KEY_CONTINUE_HOME, true)
        set(v) = put(KEY_CONTINUE_HOME, v)

    var normalize: Boolean
        get() = bool(KEY_NORMALIZE, true)
        set(v) = put(KEY_NORMALIZE, v)

    /** I file più corti di così (es. suonerie) non entrano nella libreria. 0 = nessun limite. */
    var minSeconds: Int
        get() = prefs.getInt(KEY_MIN_SECONDS, 30).coerceIn(0, 600)
        set(v) = prefs.edit().putInt(KEY_MIN_SECONDS, v).apply()

    var autoDownload: Boolean
        get() = bool(KEY_AUTO, true)
        set(v) = put(KEY_AUTO, v)

    var wifiOnly: Boolean
        get() = bool(KEY_WIFI, true)
        set(v) = put(KEY_WIFI, v)

    var lyrics: Boolean
        get() = bool(KEY_LYRICS, true)
        set(v) = put(KEY_LYRICS, v)

    var lastUpdateCheck: Long
        get() = prefs.getLong(KEY_LAST_CHECK, 0L)
        set(v) = prefs.edit().putLong(KEY_LAST_CHECK, v).apply()

    var notificationAsked: Boolean
        get() = bool(KEY_NOTIF_ASKED, false)
        set(v) = put(KEY_NOTIF_ASKED, v)

    /** Rete consentita per gli scaricamenti automatici in questo momento. */
    fun downloadsAllowed(): Boolean = autoDownload && (!wifiOnly || !isMetered())

    /**
     * Ricerca chiesta a mano (Cerca di nuovo online, Correggi titolo, Cerca di nuovo il testo):
     * basta una connessione qualsiasi. "Solo con Wi-Fi" vale solo per gli scaricamenti automatici.
     */
    fun manualAllowed(): Boolean {
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = cm.activeNetwork ?: return false
        return cm.getNetworkCapabilities(network)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    private fun isMetered(): Boolean =
        appContext.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered ?: true

    // ------------------------------------------------------------------ preferiti e recenti

    fun favorites(): Set<String> = prefs.getStringSet(KEY_FAVORITES, emptySet())?.toSet() ?: emptySet()

    fun isFavorite(key: String): Boolean = key in favorites()

    fun toggleFavorite(key: String): Boolean {
        val set = favorites().toMutableSet()
        val now = if (set.remove(key)) false else set.add(key)
        prefs.edit().putStringSet(KEY_FAVORITES, set).apply()
        return now
    }

    fun removeFavorite(key: String) {
        val set = favorites().toMutableSet()
        if (set.remove(key)) prefs.edit().putStringSet(KEY_FAVORITES, set).apply()
    }

    fun renameFavorite(oldKey: String, newKey: String) {
        val set = favorites().toMutableSet()
        if (set.remove(oldKey)) {
            set.add(newKey)
            prefs.edit().putStringSet(KEY_FAVORITES, set).apply()
        }
    }

    fun removeRecent(id: Long) {
        prefs.edit().putString(KEY_RECENT, recent().filter { it != id }.joinToString(",")).apply()
    }

    fun recent(): List<Long> = prefs.getString(KEY_RECENT, "").orEmpty()
        .split(',').mapNotNull { it.toLongOrNull() }

    fun addRecent(id: Long) {
        val list = (listOf(id) + recent().filter { it != id }).take(MAX_RECENT)
        prefs.edit().putString(KEY_RECENT, list.joinToString(",")).apply()
    }

    fun onChange(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.registerOnSharedPreferenceChangeListener(listener)

    fun removeOnChange(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.unregisterOnSharedPreferenceChangeListener(listener)

    companion object {
        const val KEY_STOP_ON_CLOSE = "stop_on_close"
        const val KEY_CONTINUE_HOME = "continue_home"
        const val KEY_NORMALIZE = "normalize"
        private const val KEY_MIN_SECONDS = "min_seconds"
        private const val KEY_AUTO = "auto_download"
        private const val KEY_WIFI = "wifi_only"
        private const val KEY_LYRICS = "lyrics"
        private const val KEY_LAST_CHECK = "last_update_check"
        private const val KEY_NOTIF_ASKED = "notification_asked"
        private const val KEY_FAVORITES = "favorites"
        private const val KEY_RECENT = "recent"
        private const val MAX_RECENT = 12
    }
}
