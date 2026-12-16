package com.comefollowreed.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.comefollowreed.MainActivity
import com.comefollowreed.core.AudioStore
import com.comefollowreed.core.KittenTts
import kotlinx.coroutines.*
import java.io.File

/**
 * Foreground service that pre-synthesizes audio clips for a Come, Follow Me week.
 *
 * Runs independently of the Activity lifecycle so synthesis continues even when
 * the screen is off or the app is backgrounded. Progress is reported via a
 * stackable notification (one per week) with a Stop action.
 *
 * Usage:
 *  - Start with [START_ACTION] extras: week_id, lesson_title, clip_texts (String[]), voice_sid
 *  - Stop a single week: send [STOP_ACTION] with week_id extra
 *  - The service self-stops when all weeks are done or cancelled.
 */
class PrepareService : Service() {

    companion object {
        const val CHANNEL_ID = "cfm_prepare"
        const val START_ACTION = "com.comefollowreed.PREPARE_START"
        const val STOP_ACTION = "com.comefollowreed.PREPARE_STOP"

        /**
         * Broadcast as synthesis progresses, so an open Activity can drive its own
         * progress bar. The notification alone was not enough: the service owns the
         * notification, so the ViewModel had no way to observe progress and the
         * in-app bar sat at zero while the notification advanced.
         */
        const val PROGRESS_ACTION = "com.comefollowreed.PREPARE_PROGRESS"
        const val EXTRA_DONE = "done"
        const val EXTRA_TOTAL = "total"

        /**
         * True when this is the last broadcast for the week - finished, stopped,
         * or failed. Without it the in-app bar has no way to know a run ended on a
         * path that never reports 100%, and would latch at "preparing" forever.
         */
        const val EXTRA_FINISHED = "finished"

        const val EXTRA_WEEK_ID = "week_id"
        const val EXTRA_LESSON_TITLE = "lesson_title"
        const val EXTRA_CLIP_TEXTS = "clip_texts"   // Array<String>
        const val EXTRA_VOICE_SID = "voice_sid"

        /**
         * Notification ids are handed out from this range rather than derived
         * from weekId.hashCode(). Progress ids start here; the stop PendingIntent
         * id is offset far enough away that it can never land on another week's
         * progress id.
         */
        private const val BASE_NOTIFICATION_ID = 1000
        private const val STOP_ID_OFFSET = 100_000

        /**
         * Memoized weekId -> notification id, so a week keeps the same id for the
         * life of the process and two weeks never share one.
         */
        private val notificationIds = java.util.concurrent.ConcurrentHashMap<String, Int>()
        private val nextNotificationId = java.util.concurrent.atomic.AtomicInteger(0)
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = mutableMapOf<String, Job>()
    private var tts: com.comefollowreed.core.TtsEngine? = null

    /**
     * Created once the engine is known, so the cache key carries the real engine
     * tag and sample rate. Constructing it in onCreate with a guessed tag would
     * write clips into a directory that the ViewModel never reads back.
     */
    private var audioStore: AudioStore? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START_ACTION -> handleStart(intent)
            STOP_ACTION -> handleStop(intent)
        }
        return START_NOT_STICKY
    }

    private fun handleStart(intent: Intent) {
        val weekId = intent.getStringExtra(EXTRA_WEEK_ID) ?: return
        val title = intent.getStringExtra(EXTRA_LESSON_TITLE) ?: weekId
        val clipTexts = intent.getStringArrayExtra(EXTRA_CLIP_TEXTS) ?: return
        val sid = intent.getIntExtra(EXTRA_VOICE_SID, 0)

        // MUST call startForeground immediately - Android kills the service
        // if this doesn't happen within ~5 seconds of startForegroundService().
        startForeground(notificationIdFor(weekId), buildProgressNotification(title, 0, clipTexts.size, weekId))

        // Cancel any existing job for this week AFTER going foreground.
        activeJobs[weekId]?.cancel()

        // Start LAZY and register before starting. launch() on an IO dispatcher
        // can begin executing immediately, so the job's finally block could run
        // activeJobs.remove(weekId) before the assignment below ever happened -
        // leaving the map empty while the job ran, and the other completion
        // paths' "is anything still active" checks reading a stale answer.
        // Declared outside the block because the finally needs it to check that
        // the map still holds THIS job before removing it.
        lateinit var job: Job
        job = serviceScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val engine = tts ?: withContext(Dispatchers.IO) {
                    // Try ML Kit first, fall back to Kitten.
                    com.comefollowreed.core.MlKitTts.create(this@PrepareService)
                        ?: com.comefollowreed.core.KittenTts.create(this@PrepareService)
                        ?: throw IllegalStateException("No TTS engine available")
                }.also {
                    tts = it
                    // Cache key comes from the engine itself, never a hardcoded guess.
                    audioStore = AudioStore(
                        root = File(filesDir, "audio"),
                        sampleRate = it.sampleRate,
                        engineTag = it.cacheTag,
                    )
                }
                val store = audioStore ?: throw IllegalStateException("Audio store not initialized")

                val totalClips = clipTexts.size
                val startTime = System.currentTimeMillis()
                var rendered = 0
                var skipped = 0

                for ((index, text) in clipTexts.withIndex()) {
                    if (!coroutineContext[Job]!!.isActive) break

                    // Keyed by the clip TEXT, so a re-prepended or reordered script
                    // re-renders only what actually changed instead of replaying
                    // the old script's audio at shifted indices.
                    if (!store.hasClip(weekId, text, sid)) {
                        val pcm = engine.synthesizeFast(text, sid = sid)
                        store.writeClip(weekId, text, pcm, sid)
                        rendered++
                    } else {
                        skipped++
                    }

                    val done = index + 1

                    // Update notification every few clips.
                    if (done % 3 == 0 || done == totalClips) {
                        withContext(Dispatchers.Main) {
                            val manager = getSystemService(NotificationManager::class.java)
                            manager.notify(notificationIdFor(weekId), buildProgressNotification(title, done, totalClips, weekId))
                        }
                        broadcastProgress(weekId, done, totalClips)
                    }
                }

                val elapsed = System.currentTimeMillis() - startTime
                android.util.Log.i("PrepareService", "Done: $rendered rendered, $skipped skipped, ${totalClips} total, ${elapsed}ms")

                if (coroutineContext[Job]!!.isActive) {
                    // Drop clips belonging to an older version of this script. They
                    // can never be read again - the key is the text - but they would
                    // otherwise accumulate on disk.
                    val pruned = store.pruneTo(weekId, clipTexts.toList(), sid)
                    if (pruned > 0) {
                        android.util.Log.i("PrepareService", "Pruned $pruned orphaned clips")
                    }
                    withContext(Dispatchers.Main) {
                        val manager = getSystemService(NotificationManager::class.java)
                        manager.notify(notificationIdFor(weekId), buildDoneNotification(title, clipTexts.size))
                        if (activeJobs.none { it.value.isActive }) {
                            stopForeground(STOP_FOREGROUND_REMOVE)
                        }
                    }
                    // Terminal: releases the in-app bar.
                    broadcastProgress(weekId, totalClips, totalClips, finished = true)
                }
            } catch (_: CancellationException) {
                withContext(Dispatchers.Main) {
                    val manager = getSystemService(NotificationManager::class.java)
                    manager.cancel(notificationIdFor(weekId))
                    if (activeJobs.none { it.value.isActive }) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                    }
                }
                broadcastProgress(weekId, 0, 0, finished = true)
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    val manager = getSystemService(NotificationManager::class.java)
                    manager.notify(
                        notificationIdFor(weekId),
                        buildErrorNotification(title, e.message ?: "Unknown error"),
                    )
                    if (activeJobs.none { it.value.isActive }) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                    }
                }
                broadcastProgress(weekId, 0, 0, finished = true)
            } finally {
                // Only remove OUR entry. A prepare for the same week started while
                // this one ran would have replaced the map value, and removing by
                // key alone would delete the newer job - after which nothing in the
                // map tracks it and the service can stopForeground out from under it.
                if (activeJobs[weekId] === job) activeJobs.remove(weekId)
            }
        }
        activeJobs[weekId] = job
        job.start()
    }

    /**
     * Tell any listening Activity how far synthesis has got.
     *
     * Explicitly scoped to this app's package so no other app can observe
     * synthesis progress.
     */
    private fun broadcastProgress(
        weekId: String,
        done: Int,
        total: Int,
        finished: Boolean = false,
    ) {
        runCatching {
            sendBroadcast(
                Intent(PROGRESS_ACTION)
                    .setPackage(packageName)
                    .putExtra(EXTRA_WEEK_ID, weekId)
                    .putExtra(EXTRA_DONE, done)
                    .putExtra(EXTRA_TOTAL, total)
                    .putExtra(EXTRA_FINISHED, finished),
            )
        }
    }

    private fun handleStop(intent: Intent) {
        val weekId = intent.getStringExtra(EXTRA_WEEK_ID) ?: return
        activeJobs[weekId]?.cancel()
        activeJobs.remove(weekId)
        // Release the in-app bar. Cancellation is also caught in the job, but this
        // fires immediately - the bar should not stay pinned while the job winds
        // down, and a Stop pressed before the job started would never be caught.
        broadcastProgress(weekId, 0, 0, finished = true)
        val manager = getSystemService(NotificationManager::class.java)
        manager.cancel(notificationIdFor(weekId))
        if (activeJobs.none { it.value.isActive }) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        tts?.release()
        tts = null
    }

    /**
     * Stable, collision-free notification id for a week.
     *
     * weekId.hashCode() was used before, which has two problems: distinct week
     * ids can collide (one week's progress notification silently replaces
     * another's, and cancelling one cancels both), and the stop PendingIntent
     * used `id + 1`, which lands on whatever id the next week was assigned.
     *
     * Ids are handed out from a dedicated range and memoized per week for the
     * life of the process, so a week always maps to the same id and two weeks
     * never share one.
     */
    private fun notificationIdFor(weekId: String): Int =
        notificationIds.getOrPut(weekId) { BASE_NOTIFICATION_ID + nextNotificationId.getAndIncrement() }

    /** Stop PendingIntent id for a week, derived so it cannot collide with any progress id. */
    private fun stopNotificationIdFor(weekId: String): Int = notificationIdFor(weekId) + STOP_ID_OFFSET

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Audio Preparation",
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = "Progress for pre-rendering lesson audio" }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun buildProgressNotification(title: String, done: Int, total: Int, weekId: String): Notification {
        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = PendingIntent.getService(
            this, stopNotificationIdFor(weekId),
            Intent(this, PrepareService::class.java).apply {
                action = STOP_ACTION
                putExtra(EXTRA_WEEK_ID, weekId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Processing: $title")
            .setContentText("$done / $total clips")
            .setProgress(total, done, false)
            .setContentIntent(contentIntent)
            .addAction(0, "Stop", stopIntent)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun buildDoneNotification(title: String, clipCount: Int): Notification {
        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Lesson audio ready")
            .setContentText("$clipCount clips synthesized for $title. Tap to listen.")
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .build()
    }

    private fun buildErrorNotification(title: String, error: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Audio preparation failed")
            .setContentText("$title: $error")
            .setAutoCancel(true)
            .build()
    }
}