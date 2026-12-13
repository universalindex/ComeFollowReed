package com.comefollowreed.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.PowerManager
import com.comefollowreed.MainActivity
import com.comefollowreed.R

/**
 * Foreground service that keeps audio playback alive when the screen is off
 * or the app is backgrounded, and shows a persistent media-style notification
 * that sits above regular notifications (like Spotify/YouTube Music).
 *
 * Uses the framework [MediaSession] + [Notification.MediaStyle] so Android
 * renders it as a true media control. Does NOT own the audio —
 * PlaybackController still drives AudioTrack from the ViewModel's scope.
 *
 * Command routing is single-channel. Transport commands arrive either via
 * [MediaSession.Callback] (lock screen, headset, Android Auto) or via a
 * notification action, and both funnel into [commands]. The service never
 * sends an intent back to itself to change state.
 *
 * It used to do exactly that: ACTION_PAUSE set isPlaying=false, then called
 * listener.onPlaybackPause(), which called ViewModel.pause(). Since the
 * ViewModel no longer forwarded the action back (to break that loop), the two
 * channels drifted apart and the notification could show a different state
 * than the player. There were also two content-update paths - ACTION_START
 * re-sent per clip, re-acquiring the wake lock every time, and an
 * updatePlaybackInfo() method with no callers at all.
 */
class PlaybackService : android.app.Service() {

    companion object {
        const val CHANNEL_ID = "cfm_playback"
        const val NOTIFICATION_ID = 1

        /**
         * Start foreground playback with the current clip's content.
         *
         * This is the only action that carries state. Transport commands
         * (play/pause/skip/stop) go through [MediaSession] and [commands], never
         * through intents - see the class KDoc for why.
         */
        const val ACTION_START = "com.comefollowreed.PLAYBACK_START"
        const val ACTION_STOP = "com.comefollowreed.PLAYBACK_STOP"

        const val EXTRA_CLIP_TEXT = "clip_text"
        const val EXTRA_CITATION = "citation"
        const val EXTRA_IS_PLAYING = "is_playing"

        /**
         * Notification transport actions. Unlike the old ACTION_PAUSE/ACTION_RESUME
         * pair, these carry no state and the handler never mutates isPlaying -
         * it forwards to the ViewModel, which reports the new state back through
         * updatePlaybackInfo().
         */
        const val ACTION_COMMAND = "com.comefollowreed.PLAYBACK_COMMAND"
        const val EXTRA_COMMAND = "command"
        const val CMD_PLAY_PAUSE = "play_pause"
        const val CMD_SKIP_NEXT = "skip_next"
        const val CMD_SKIP_PREV = "skip_prev"

        /**
         * Single command channel from the UI/notification back into the player.
         *
         * Replaces a static `var listener` that held an Activity-scoped
         * ViewModel for the life of the process. MediaSession.Callback and the
         * notification actions both funnel here, so there is exactly one path
         * and no way for the service to hold a stale or leaked ViewModel.
         *
         * Set by the ViewModel while playback is active, cleared in onCleared().
         */
        @Volatile
        var commands: PlaybackCommands? = null

        /**
         * The live service instance, or null when it is not running.
         *
         * Lets the ViewModel push content updates without going through an
         * Intent. Unlike the old static `listener`, this is an application
         * service rather than an Activity-scoped object, and it is nulled in
         * onDestroy so it can never outlive the service it points at.
         */
        @Volatile
        var instance: PlaybackService? = null
    }

    /** Transport commands. Implemented by the ViewModel, invoked by the service. */
    interface PlaybackCommands {
        fun onPlayPause()
        fun onStop()
        fun onSkipNext()
        fun onSkipPrevious()
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var currentClipText: String = ""
    private var currentCitation: String? = null
    private var isPlaying: Boolean = false

    /**
     * True once startForeground() has been called. Notification updates are
     * skipped until then so a state change arriving before the service is
     * foregrounded does not throw or post a notification with no foreground
     * service behind it.
     */
    private var isForeground: Boolean = false

    private var mediaSession: MediaSession? = null

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        createMediaSession()
        instance = this
    }

    private fun createMediaSession() {
        mediaSession = MediaSession(this, "ComeFollowReedPlayback").apply {
            setCallback(object : MediaSession.Callback() {
                // Play/Pause is one toggle here, matching the notification action,
                // so the two entry points cannot disagree about what was pressed.
                override fun onPlay() { commands?.onPlayPause() }
                override fun onPause() { commands?.onPlayPause() }
                override fun onSkipToNext() { commands?.onSkipNext() }
                override fun onSkipToPrevious() { commands?.onSkipPrevious() }
                override fun onStop() { commands?.onStop() }
            })
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                currentClipText = intent.getStringExtra(EXTRA_CLIP_TEXT) ?: ""
                currentCitation = intent.getStringExtra(EXTRA_CITATION)
                isPlaying = intent.getBooleanExtra(EXTRA_IS_PLAYING, true)
                if (isPlaying) acquireWakeLock() else releaseWakeLock()
                updateMediaSessionState()
                startForeground(NOTIFICATION_ID, buildNotification())
                isForeground = true
            }
            ACTION_COMMAND -> {
                // Forward only. The ViewModel owns playback state and reports the
                // result back via updatePlaybackInfo(), which rebuilds this
                // notification - so the button label always matches the player.
                when (intent.getStringExtra(EXTRA_COMMAND)) {
                    CMD_PLAY_PAUSE -> commands?.onPlayPause()
                    CMD_SKIP_NEXT -> commands?.onSkipNext()
                    CMD_SKIP_PREV -> commands?.onSkipPrevious()
                }
            }
            ACTION_STOP -> {
                releaseWakeLock()
                mediaSession?.isActive = false
                isForeground = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    /**
     * Refresh notification content and state. Called by the ViewModel whenever
     * the clip, citation, or playing state changes - this is the single content
     * path, replacing both the per-clip ACTION_START re-send and the unused
     * updatePlaybackInfo() method.
     */
    fun updatePlaybackInfo(clipText: String, citation: String?, playing: Boolean) {
        currentClipText = clipText
        currentCitation = citation
        isPlaying = playing
        if (isPlaying) acquireWakeLock() else releaseWakeLock()
        updateMediaSessionState()
        if (isForeground) updateNotification()
    }

    private fun updateMediaSessionState() {
        val state = if (isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        mediaSession?.setPlaybackState(
            PlaybackState.Builder()
                .setState(state, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1.0f)
                .setActions(
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT or
                    PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackState.ACTION_STOP
                )
                .build()
        )
    }

    private fun updateNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ComeFollowReed::Playback")
            .apply { setReferenceCounted(false); acquire(4 * 60 * 60 * 1000L) }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseWakeLock()
        mediaSession?.release()
        mediaSession = null
        isForeground = false
        if (instance === this) instance = null
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Lesson Playback",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Controls for lesson audio playback"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title = currentCitation ?: "Come, Follow Me"
        val body = if (currentClipText.length > 80) {
            currentClipText.take(77) + "..."
        } else {
            currentClipText
        }

        // Use the native Notification.Builder (not NotificationCompat) so we can
        // use the framework's Notification.MediaStyle, which renders as a true
        // persistent media control above regular notifications.
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(contentIntent)
            .setOngoing(isPlaying)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setColor(getColor(R.color.purple_500))

        // Transport controls. Each action is a PendingIntent back into this
        // service, but the handler forwards to [commands] and does NOT mutate
        // isPlaying itself - the ViewModel owns the state and reports back via
        // updatePlaybackInfo(), which rebuilds the notification. That is what
        // keeps the button and the player from disagreeing.
        builder.addAction(
            Notification.Action.Builder(
                null, "Previous",
                commandPendingIntent(CMD_SKIP_PREV, 1),
            ).build()
        )

        builder.addAction(
            Notification.Action.Builder(
                null, if (isPlaying) "Pause" else "Play",
                commandPendingIntent(CMD_PLAY_PAUSE, 2),
            ).build()
        )

        builder.addAction(
            Notification.Action.Builder(
                null, "Next",
                commandPendingIntent(CMD_SKIP_NEXT, 3),
            ).build()
        )

        // Framework MediaStyle with session token = persistent media notification.
        builder.setStyle(
            Notification.MediaStyle()
                .setMediaSession(mediaSession?.sessionToken)
                .setShowActionsInCompactView(0, 1, 2)
        )

        return builder.build()
    }

    private fun commandPendingIntent(command: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this, requestCode,
            Intent(this, PlaybackService::class.java).apply {
                action = ACTION_COMMAND
                putExtra(EXTRA_COMMAND, command)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
}