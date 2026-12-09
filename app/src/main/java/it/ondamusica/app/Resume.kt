package it.ondamusica.app

import android.content.Context
import androidx.media3.common.Player

/** Ultima coda ascoltata, per ripartire da dove eri alla prossima apertura dell'app. */
data class ResumeState(
    val ids: List<Long>,
    val index: Int,
    val positionMs: Long,
    val shuffle: Boolean,
    val repeatMode: Int,
    val label: String,
)

object ResumeStore {
    private const val FILE = "resume"
    private const val MAX_ITEMS = 5000

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Salva coda e posizione del player. Una coda vuota non cancella quella salvata. */
    fun save(context: Context, player: Player) {
        val count = player.mediaItemCount
        if (count == 0) return
        val ids = ArrayList<Long>(minOf(count, MAX_ITEMS))
        var current = player.currentMediaItemIndex
        // Con code enormi si tiene una finestra attorno al brano in ascolto
        val start = if (count > MAX_ITEMS) (current - MAX_ITEMS / 2).coerceIn(0, count - MAX_ITEMS) else 0
        val end = minOf(count, start + MAX_ITEMS)
        for (i in start until end) {
            val id = player.getMediaItemAt(i).mediaId.toLongOrNull()
            if (id != null) {
                ids += id
            } else if (i < current) {
                current--
            }
        }
        current -= start
        if (ids.isEmpty()) return
        prefs(context).edit()
            .putString("ids", ids.joinToString(","))
            .putInt("index", current.coerceIn(0, ids.size - 1))
            .putLong("position", player.currentPosition.coerceAtLeast(0L))
            .putBoolean("shuffle", player.shuffleModeEnabled)
            .putInt("repeat", player.repeatMode)
            .apply()
    }

    fun saveLabel(context: Context, label: String) {
        prefs(context).edit().putString("label", label).apply()
    }

    fun load(context: Context): ResumeState? {
        val p = prefs(context)
        val ids = p.getString("ids", "").orEmpty().split(',').mapNotNull { it.toLongOrNull() }
        if (ids.isEmpty()) return null
        return ResumeState(
            ids = ids,
            index = p.getInt("index", 0).coerceIn(0, ids.size - 1),
            positionMs = p.getLong("position", 0L).coerceAtLeast(0L),
            shuffle = p.getBoolean("shuffle", false),
            repeatMode = p.getInt("repeat", Player.REPEAT_MODE_OFF),
            label = Safety.cleanText(p.getString("label", ""), 120),
        )
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }
}
