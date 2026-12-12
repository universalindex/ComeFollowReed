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
 */
class PlaybackService : android.app.Service() {

    companion object {
        const val CHANNEL_ID = "cfm_playback"
        const val NOTIFICATION_ID = 1

        const val ACTION_START = "com.comefollowreed.PLAYBACK_START"
        const val ACTION_STOP = "com.comefollowreed.PLAYBACK_STOP"
        const val ACTION_PAUSE = "com.comefollowreed.PLAYBACK_PAUSE"
        const val ACTION_RESUME = "com.comefollowreed.PLAYBACK_RESUME"
        const val ACTION_SKIP_NEXT = "com.comefollowreed.PLAYBACK_SKIP_NEXT"
        const val ACTION_SKIP_PREV = "com.comefollowreed.PLAYBACK_SKIP_PREV"

        const val EXTRA_CLIP_TEXT = "clip_text"
        const val EXTRA_CITATION = "citation"
        const val EXTRA_IS_PLAYING = "is_playing"

        /** Singleton listener set by the ViewModel so the service can call back. */
        var listener: PlaybackListener? = null
    }

    interface PlaybackListener {
        fun onPlaybackPause()
        fun onPlaybackResume()
        fun onPlaybackStop()
        fun onSkipNext()
        fun onSkipPrevious()
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var currentClipText: String = ""
    private var currentCitation: String? = null
    private var isPlaying: Boolean = false
    private var mediaSession: MediaSession? = null

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        createMediaSession()
    }

    private fun createMediaSession() {
        mediaSession = MediaSession(this, "ComeFollowReedPlayback").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { listener?.onPlaybackResume() }
                override fun onPause() { listener?.onPlaybackPause() }
                override fun onSkipToNext() { listener?.onSkipNext() }
                override fun onSkipToPrevious() { listener?.onSkipPrevious() }
                override fun onStop() { listener?.onPlaybackStop() }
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
                acquireWakeLock()
                updateMediaSessionState()
                startForeground(NOTIFICATION_ID, buildNotification())
            }
            ACTION_PAUSE -> {
                isPlaying = false
                updateMediaSessionState()
                updateNotification()
                listener?.onPlaybackPause()
            }
            ACTION_RESUME -> {
                isPlaying = true
                updateMediaSessionState()
                updateNotification()
                listener?.onPlaybackResume()
            }
            ACTION_SKIP_NEXT -> listener?.onSkipNext()
            ACTION_SKIP_PREV -> listener?.onSkipPrevious()
            ACTION_STOP -> {
                releaseWakeLock()
                mediaSession?.isActive = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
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

    /** Update the notification content (called by ViewModel when clip changes). */
    fun updatePlaybackInfo(clipText: String, citation: String?, playing: Boolean) {
        currentClipText = clipText
        currentCitation = citation
        isPlaying = playing
        if (isPlaying) acquireWakeLock() else releaseWakeLock()
        updateMediaSessionState()
        updateNotification()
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

        // Previous
        builder.addAction(
            Notification.Action.Builder(
                null, "Previous",
                servicePendingIntent(ACTION_SKIP_PREV, 1),
            ).build()
        )

        // Play/Pause toggle
        if (isPlaying) {
            builder.addAction(
                Notification.Action.Builder(
                    null, "Pause",
                    servicePendingIntent(ACTION_PAUSE, 2),
                ).build()
            )
        } else {
            builder.addAction(
                Notification.Action.Builder(
                    null, "Play",
                    servicePendingIntent(ACTION_RESUME, 3),
                ).build()
            )
        }

        // Next
        builder.addAction(
            Notification.Action.Builder(
                null, "Next",
                servicePendingIntent(ACTION_SKIP_NEXT, 4),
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

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent {
        return PendingIntent.getService(
            this, requestCode,
            Intent(this, PlaybackService::class.java).apply { this.action = action },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}