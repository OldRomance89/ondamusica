package it.ondamusica.app

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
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
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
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
            return if (trusted) super.onConnect(session, controller) else MediaSession.ConnectionResult.reject()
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

    companion object {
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
