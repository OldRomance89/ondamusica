package it.ondamusica.app

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * Servizio di riproduzione.
 *
 * - Home e schermo spento: la musica continua (servizio in primo piano con notifica).
 * - Chiusura dalle app recenti: la musica si ferma (impostazione "Ferma la musica quando chiudo l'app").
 * - Accetta solo controller fidati e riproduce solo brani della libreria del telefono (content://media).
 */
class PlaybackService : MediaSessionService() {

    private var session: MediaSession? = null
    private var exoPlayer: ExoPlayer? = null
    private lateinit var prefs: Prefs
    private val agc = AutoGain()
    private val handler = Handler(Looper.getMainLooper())

    /** Mentre suona, la posizione viene salvata ogni 10 secondi (serve a "riprendi da dove eri"). */
    private val periodicSave = object : Runnable {
        override fun run() {
            session?.player?.let { if (it.isPlaying) ResumeStore.save(this@PlaybackService, it) }
            handler.postDelayed(this, 10_000)
        }
    }

    private val resumeListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_IS_PLAYING_CHANGED,
                    Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                    Player.EVENT_REPEAT_MODE_CHANGED,
                    Player.EVENT_POSITION_DISCONTINUITY,
                )
            ) {
                ResumeStore.save(this@PlaybackService, player)
            }
        }
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == Prefs.KEY_NORMALIZE) agc.enabled = prefs.normalize
    }

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        agc.enabled = prefs.normalize
        prefs.onChange(prefsListener)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        // Volume uniforme: il nostro processore audio entra nella catena di ExoPlayer
        val loudness = LoudnessProcessor(agc)
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(arrayOf<AudioProcessor>(loudness))
                .build()
        }

        val player = ExoPlayer.Builder(this, renderersFactory)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            // Tiene sveglia la CPU mentre suona, anche a schermo spento
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()

        exoPlayer = player

        val sessionActivity = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, player)
            .setSessionActivity(sessionActivity)
            .setCallback(SessionCallback())
            .build()

        player.addListener(resumeListener)
        handler.postDelayed(periodicSave, 10_000)

        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this).build().apply {
                setSmallIcon(R.drawable.ic_note)
            }
        )
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    /** App scorsa via dalle app recenti. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = session?.player
        if (player == null || prefs.stopOnClose || !player.playWhenReady || player.mediaItemCount == 0) {
            player?.let { ResumeStore.save(this, it) }
            player?.run {
                pause()
                stop()
                clearMediaItems()
            }
            stopSelf()
        }
    }

    override fun onDestroy() {
        prefs.removeOnChange(prefsListener)
        handler.removeCallbacks(periodicSave)
        session?.player?.let { ResumeStore.save(this, it) }
        session?.run {
            player.release()
            release()
        }
        session = null
        exoPlayer = null
        super.onDestroy()
    }

    private inner class SessionCallback : MediaSession.Callback {

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            val trusted = controller.packageName == packageName ||
                session.isMediaNotificationController(controller) ||
                session.isAutoCompanionController(controller) ||
                session.isAutomotiveController(controller) ||
                controller.packageName in TRUSTED_PACKAGES
            if (!trusted) return MediaSession.ConnectionResult.reject()
            if (controller.packageName != packageName) return super.onConnect(session, controller)
            // Solo l'app stessa può riordinare la coda casuale
            val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                .add(SessionCommand(CMD_SHUFFLE_ORDER, Bundle.EMPTY))
                .add(SessionCommand(CMD_PLAY_NEXT, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(commands)
                .build()
        }

        /** Nuovo ordine della riproduzione casuale, deciso trascinando i brani nella coda. */
        @OptIn(UnstableApi::class)
        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (controller.packageName != packageName) {
                return super.onCustomCommand(session, controller, customCommand, args)
            }
            if (customCommand.customAction == CMD_PLAY_NEXT) {
                val player = exoPlayer
                val track = MusicLibrary.find(args.getLong(KEY_ID, -1L))
                if (player == null || track == null) {
                    @Suppress("DEPRECATION")
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE))
                }
                playNext(player, track)
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (customCommand.customAction != CMD_SHUFFLE_ORDER) {
                return super.onCustomCommand(session, controller, customCommand, args)
            }
            val player = exoPlayer
            val order = args.getIntArray(KEY_ORDER)
            val count = player?.mediaItemCount ?: 0
            val valid = player != null && order != null && order.size == count &&
                order.sorted() == (0 until count).toList()
            if (!valid) {
                @Suppress("DEPRECATION")
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE))
            }
            player!!.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(order!!, System.nanoTime()))
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        /** Solo brani della libreria del telefono: ogni URI viene ricontrollato. */
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> {
            val resolved = mediaItems.mapNotNull { item ->
                val uri = item.requestMetadata.mediaUri ?: item.localConfiguration?.uri
                if (MusicLibrary.isLibraryUri(uri)) item.buildUpon().setUri(uri).build() else null
            }.toMutableList()
            return if (resolved.isEmpty() && mediaItems.isNotEmpty()) {
                Futures.immediateFailedFuture<MutableList<MediaItem>>(IllegalArgumentException("Brano non valido"))
            } else {
                Futures.immediateFuture(resolved)
            }
        }
    }

    /** Indici della coda nell'ordine in cui verranno suonati (anche con la riproduzione casuale). */
    private fun playOrder(player: Player): MutableList<Int> {
        val timeline = player.currentTimeline
        val order = ArrayList<Int>(timeline.windowCount)
        if (timeline.isEmpty) return order
        val shuffle = player.shuffleModeEnabled
        var i = timeline.getFirstWindowIndex(shuffle)
        while (i != C.INDEX_UNSET && order.size < timeline.windowCount) {
            order += i
            i = timeline.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, shuffle)
        }
        return order
    }

    /**
     * "Riproduci dopo questo": il brano diventa il prossimo, subito dopo quello in ascolto,
     * anche con la riproduzione casuale. Se è già tra i successivi viene spostato, non duplicato.
     */
    @OptIn(UnstableApi::class)
    private fun playNext(player: ExoPlayer, track: Track) {
        val item = track.toMediaItem(this)
        if (player.mediaItemCount == 0) {
            player.setMediaItem(item)
            player.prepare()
            player.play()
            return
        }
        val current = player.currentMediaItemIndex
        if (player.getMediaItemAt(current).mediaId == item.mediaId) return // è già quello in ascolto
        val order = playOrder(player)
        val currentPos = order.indexOf(current).coerceAtLeast(0)
        val existingPos = (currentPos + 1 until order.size)
            .firstOrNull { player.getMediaItemAt(order[it]).mediaId == item.mediaId }

        if (!player.shuffleModeEnabled) {
            if (existingPos != null) {
                val from = order[existingPos]
                player.moveMediaItem(from, current + 1)
            } else {
                player.addMediaItem(current + 1, item)
            }
            return
        }
        // Casuale: si aggiunge in fondo e poi si riscrive l'ordine casuale mettendolo subito dopo
        val newIndex: Int
        if (existingPos != null) {
            newIndex = order.removeAt(existingPos)
        } else {
            player.addMediaItem(player.mediaItemCount, item)
            newIndex = player.mediaItemCount - 1
        }
        order.add(order.indexOf(current) + 1, newIndex)
        if (order.size == player.mediaItemCount) {
            player.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(order.toIntArray(), System.nanoTime()))
        }
    }

    companion object {
        const val CMD_PLAY_NEXT = "it.ondamusica.app.PLAY_NEXT"
        const val KEY_ID = "id"
        const val CMD_SHUFFLE_ORDER = "it.ondamusica.app.SHUFFLE_ORDER"
        const val KEY_ORDER = "order"

        /** Controller di sistema fidati, oltre a quelli riconosciuti direttamente da Media3. */
        private val TRUSTED_PACKAGES = setOf(
            "com.android.systemui",
            "com.android.bluetooth",
            "com.google.android.projection.gearhead",
            "com.google.android.googlequicksearchbox",
            "android.media.session.MediaController",
        )
    }
}
