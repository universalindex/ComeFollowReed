package com.comefollowreed

import android.content.Context
import android.os.Bundle
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.LastPage
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.comefollowreed.core.ComeFollowMeSchedule
import com.comefollowreed.service.PrepareService
import com.comefollowreed.ui.LessonViewModel
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val notificationPermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { /* Permission result ignored - notifications just won't show if denied */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        requestNotificationPermissionIfNeeded()
        handleStopPrepareIntent(intent)
        setContent {
            val isDark = isSystemInDarkTheme()
            MaterialTheme(
                colorScheme = if (isDark) darkColorScheme() else lightColorScheme(),
            ) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    MainScreen()
                }
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        handleStopPrepareIntent(intent)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(
                android.Manifest.permission.POST_NOTIFICATIONS
            )
        }
    }

    private fun handleStopPrepareIntent(intent: android.content.Intent?) {
        if (intent?.action == "com.comefollowreed.STOP_PREPARE") {
            val weekId = intent.getStringExtra("week_id") ?: return
            // Stop via the service directly (works even if Activity is restarting).
            val stopIntent = android.content.Intent(this, com.comefollowreed.service.PrepareService::class.java).apply {
                action = com.comefollowreed.service.PrepareService.STOP_ACTION
                putExtra(com.comefollowreed.service.PrepareService.EXTRA_WEEK_ID, weekId)
            }
            startService(stopIntent)
        }
    }
}

@Composable
private fun MainScreen(viewModel: LessonViewModel = viewModel()) {
    val phase by viewModel.phase.collectAsState()
    val error by viewModel.error.collectAsState()
    val clips by viewModel.clips.collectAsState()
    val lessonTitle by viewModel.lessonTitle.collectAsState()

    val playbackState by viewModel.playbackState.collectAsState()
    val totalClips by viewModel.totalClips.collectAsState()
    // Index, text, and citation arrive as one value so the UI can never render a
    // new position against the previous clip's text.
    val currentClip by viewModel.currentClip.collectAsState()
    val currentIndex = currentClip.index
    val currentClipText = currentClip.text
    val currentCitation = currentClip.citation

    val voiceSid by viewModel.voiceSid.collectAsState()
    val voices by viewModel.voices.collectAsState()

    val isPreparingAll by viewModel.isPreparingAll.collectAsState()
    val prepareProgress by viewModel.prepareProgress.collectAsState()

    // Whether the "Audio Options" section (voice + prepare) is expanded.
    var optionsExpanded by remember { mutableStateOf(false) }

    // Drive the in-app prepare bar from the service. The notification alone was
    // not enough: the service owns it, so the ViewModel never heard about
    // progress and the bar sat at zero while the notification advanced.
    val appContext = LocalContext.current.applicationContext

    DisposableEffect(appContext) {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(ctx: android.content.Context, intent: android.content.Intent) {
                viewModel.onPrepareProgress(
                    weekId = intent.getStringExtra(PrepareService.EXTRA_WEEK_ID).orEmpty(),
                    done = intent.getIntExtra(PrepareService.EXTRA_DONE, 0),
                    total = intent.getIntExtra(PrepareService.EXTRA_TOTAL, 0),
                    finished = intent.getBooleanExtra(PrepareService.EXTRA_FINISHED, false),
                )
            }
        }
        // RECEIVER_NOT_EXPORTED: only this app sends the progress broadcast, and
        // Android 13+ requires the flag to be stated explicitly. The constant is
        // API 33, so older releases use the unflagged overload - the receiver is
        // still private because the sender sets the package on the intent.
        val filter = android.content.IntentFilter(PrepareService.PROGRESS_ACTION)

        @Suppress("DEPRECATION")
        appContext.registerReceiver(
            receiver,
            filter,
            null,
            null,
            if (android.os.Build.VERSION.SDK_INT >= 33) Context.RECEIVER_NOT_EXPORTED else 0,
        )
        onDispose { appContext.unregisterReceiver(receiver) }
    }

    LaunchedEffect(Unit) {
        viewModel.prepare()
        viewModel.loadVoices()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        // WebView takes all remaining space above the audio panel.
        val currentDate by viewModel.currentDate.collectAsState()
        var sidePanelUrl by remember { mutableStateOf<String?>(null) }
        Box(modifier = Modifier.weight(1f)) {
            WebViewScreen(
                url = ComeFollowMeSchedule.urlFor(currentDate ?: java.time.LocalDate.now()),
                modifier = Modifier.fillMaxSize(),
                onSwipeLeft = { viewModel.nextWeek() },
                onSwipeRight = { viewModel.previousWeek() },
                onUrlChanged = { newUrl ->
                    val newDate = ComeFollowMeSchedule.dateFromUrl(newUrl)
                    if (newDate != null) {
                        viewModel.onLessonUrlChanged(newDate)
                    }
                },
                onInPageLinkClick = { linkUrl ->
                    sidePanelUrl = linkUrl
                },
            )
            // Side panel for in-page links (dismissible, non-recursive).
            sidePanelUrl?.let { panelUrl ->
                SidePanel(
                    url = panelUrl,
                    onDismiss = { sidePanelUrl = null },
                )
            }
        }

        // Persistent audio panel - never disappears, never blocks the WebView.
        AudioPanel(
            phase = phase,
            error = error,
            clipCount = clips.size,
            lessonTitle = lessonTitle,
            playbackState = playbackState,
            currentIndex = currentIndex,
            totalClips = totalClips,
            currentClipText = currentClipText,
            currentCitation = currentCitation,
            voiceSid = voiceSid,
            voices = voices,
            engineName = viewModel.engineName.collectAsState().value,
            isPreparingAll = isPreparingAll,
            prepareProgress = prepareProgress,
            cachedClipCount = viewModel.cachedClipCount.collectAsState().value,
            cachedVoiceCount = viewModel.cachedVoiceSids.collectAsState().value.size,
            optionsExpanded = optionsExpanded,
            onToggleOptions = { optionsExpanded = !optionsExpanded },
            onPrepareAll = { viewModel.prepareAll() },
            onPlay = { viewModel.play() },
            onPause = { viewModel.pause() },
            onResume = { viewModel.resume() },
            onStop = { viewModel.stop() },
            onSeekTo = { viewModel.seekTo(it) },
            onSkipNext = { viewModel.skipNext() },
            onSkipPrevious = { viewModel.skipPrevious() },
            onSkipToStart = { viewModel.skipToStart() },
            onSkipToEnd = { viewModel.skipToEnd() },
            onVoiceChange = { viewModel.setVoice(it) },
            onRetry = { viewModel.prepare() },
            onClearAllAudio = { viewModel.clearAllAudio() },
        )
    }
}

@Composable
private fun AudioPanel(
    phase: LessonViewModel.Phase,
    error: String?,
    clipCount: Int,
    lessonTitle: String,
    playbackState: com.comefollowreed.core.PlaybackController.State,
    currentIndex: Int,
    totalClips: Int,
    currentClipText: String,
    currentCitation: String?,
    voiceSid: Int,
    voices: List<String>,
    engineName: String,
    isPreparingAll: Boolean,
    prepareProgress: Pair<Int, Int>,
    cachedClipCount: Int,
    cachedVoiceCount: Int,
    optionsExpanded: Boolean,
    onToggleOptions: () -> Unit,
    onPrepareAll: () -> Unit,
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    onSeekTo: (Int) -> Unit,
    onSkipNext: () -> Unit,
    onSkipPrevious: () -> Unit,
    onSkipToStart: () -> Unit,
    onSkipToEnd: () -> Unit,
    onVoiceChange: (Int) -> Unit,
    onRetry: () -> Unit,
    onClearAllAudio: () -> Unit,
) {
    // Where the slider thumb is during a drag, or null when not dragging. Held
    // here rather than seeking per frame - see the Slider below.
    var dragIndex by remember { mutableStateOf<Int?>(null) }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        tonalElevation = 3.dp,
        shadowElevation = 8.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Citation banner (shown when reading scripture).
            if (currentCitation != null) {
                Text(
                    text = currentCitation,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 2.dp),
                    textAlign = TextAlign.Center,
                )
            }

            // Current clip text.
            if (currentClipText.isNotEmpty()) {
                Text(
                    text = currentClipText,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(4.dp))
            }

            // Progress bar + skip controls row.
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onSkipToStart, enabled = clipCount > 0 && currentIndex > 0) {
                    Icon(Icons.Filled.FirstPage, contentDescription = "Skip to start")
                }
                IconButton(onClick = onSkipPrevious, enabled = clipCount > 0 && currentIndex > 0) {
                    Icon(Icons.Filled.SkipPrevious, contentDescription = "Previous clip")
                }
                // onValueChange fires on EVERY frame of a drag, and each one used to
                // run a full seek: cancel the loop, build an AudioTrack, start playing.
                // Dragging fired dozens of those, so the player restarted continuously
                // and pause() could not stop it - it paused the track the PREVIOUS
                // frame had made, while the newest frame's track kept playing.
                //
                // Track the drag locally and commit once on release. The thumb still
                // follows the finger; only the seek is deferred.
                Slider(
                    value = if (clipCount > 0) (dragIndex ?: currentIndex).toFloat() else 0f,
                    onValueChange = { dragIndex = it.toInt() },
                    onValueChangeFinished = {
                        val target = dragIndex
                        dragIndex = null
                        if (target != null) onSeekTo(target)
                    },
                    valueRange = 0f..(clipCount - 1).coerceAtLeast(0).toFloat(),
                    modifier = Modifier.weight(1f),
                    enabled = clipCount > 0,
                )
                IconButton(onClick = onSkipNext, enabled = clipCount > 0 && currentIndex < clipCount - 1) {
                    Icon(Icons.Filled.SkipNext, contentDescription = "Next clip")
                }
                IconButton(onClick = onSkipToEnd, enabled = clipCount > 0 && currentIndex < clipCount - 1) {
                    Icon(Icons.AutoMirrored.Filled.LastPage, contentDescription = "Skip to end")
                }
            }

            // Clip counter + options toggle.
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = if (totalClips > 0) "Clip ${currentIndex + 1} of $totalClips" else "No clips loaded",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = onToggleOptions) {
                    Text(if (optionsExpanded) "Hide options" else "Audio options")
                }
            }

            // Play / Pause button - centered.
            Spacer(modifier = Modifier.height(4.dp))
            when (phase) {
                LessonViewModel.Phase.ERROR -> {
                    Button(onClick = onRetry) { Text("Retry") }
                }
                LessonViewModel.Phase.FETCHING, LessonViewModel.Phase.EXTRACTING,
                LessonViewModel.Phase.BUILDING, LessonViewModel.Phase.SYNTHESIZING -> {
                    CircularProgressIndicator(modifier = Modifier.size(36.dp))
                }
                else -> {
                    when (playbackState) {
                        com.comefollowreed.core.PlaybackController.State.PLAYING,
                        com.comefollowreed.core.PlaybackController.State.RENDERING -> {
                            FilledIconButton(onClick = onPause, modifier = Modifier.size(56.dp)) {
                                Icon(Icons.Filled.Pause, contentDescription = "Pause", modifier = Modifier.size(32.dp))
                            }
                        }
                        com.comefollowreed.core.PlaybackController.State.PAUSED -> {
                            Row(
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                FilledIconButton(onClick = onResume) {
                                    Icon(Icons.Filled.PlayArrow, contentDescription = "Resume")
                                }
                                Spacer(modifier = Modifier.width(12.dp))
                                FilledTonalIconButton(onClick = onStop) {
                                    Icon(Icons.Filled.Stop, contentDescription = "Stop")
                                }
                            }
                        }
                        else -> {
                            FilledIconButton(
                                onClick = onPlay,
                                enabled = clipCount > 0,
                                modifier = Modifier.size(56.dp),
                            ) {
                                Icon(Icons.Filled.PlayArrow, contentDescription = "Play", modifier = Modifier.size(32.dp))
                            }
                        }
                    }
                }
            }

            // --- COLLAPSIBLE OPTIONS SECTION ---
            if (optionsExpanded) {
                Spacer(modifier = Modifier.height(8.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(8.dp))

                // Status line.
                Text(
                    text = when (phase) {
                        LessonViewModel.Phase.IDLE -> "Ready"
                        LessonViewModel.Phase.FETCHING -> "Fetching lesson..."
                        LessonViewModel.Phase.EXTRACTING -> "Extracting sections..."
                        LessonViewModel.Phase.BUILDING -> "Building script..."
                        LessonViewModel.Phase.SYNTHESIZING -> "Synthesizing audio..."
                        LessonViewModel.Phase.READY -> lessonTitle.ifEmpty { "Ready ($clipCount clips)" }
                        LessonViewModel.Phase.PLAYING -> "Playing..."
                        LessonViewModel.Phase.ERROR -> "Error: ${error ?: "unknown"}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Spacer(modifier = Modifier.height(8.dp))

                // Engine indicator.
                Text(
                    text = "Engine: $engineName",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(4.dp))

                // Voice picker.
                if (voices.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Voice:", style = MaterialTheme.typography.labelMedium)
                        var expanded by remember { mutableStateOf(false) }
                        Box {
                            OutlinedButton(onClick = { expanded = true }) {
                                Text(voices.getOrNull(voiceSid) ?: "Voice $voiceSid")
                            }
                            DropdownMenu(
                                expanded = expanded,
                                onDismissRequest = { expanded = false },
                            ) {
                                voices.forEachIndexed { index, name ->
                                    DropdownMenuItem(
                                        text = { Text(name) },
                                        onClick = {
                                            onVoiceChange(index)
                                            expanded = false
                                        },
                                    )
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                }

                // Cache status: how much of this week is already rendered for the
                // selected voice, and which voices have anything cached at all.
                // Without this there was no way to tell a cached week from one that
                // would still have to synthesize on first playback.
                if (clipCount > 0 && !isPreparingAll) {
                    val ready = cachedClipCount
                    when {
                        ready >= clipCount -> Text(
                            text = "Audio cached for this voice ($clipCount clips)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        ready > 0 -> Text(
                            text = "Audio cached: $ready/$clipCount clips for this voice",
                            style = MaterialTheme.typography.labelSmall,
                        )
                        else -> Text(
                            text = if (cachedVoiceCount > 0) {
                                "Not cached for this voice ($cachedVoiceCount other voices cached)"
                            } else {
                                "Not cached - will synthesize on first playback"
                            },
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }

                // Prepare All button.
                if (clipCount > 0 && !isPreparingAll) {
                    OutlinedButton(
                        onClick = onPrepareAll,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Prepare All Audio ($clipCount clips)")
                    }
                }

                // Prepare progress.
                if (isPreparingAll) {
                    val (done, total) = prepareProgress
                    LinearProgressIndicator(
                        progress = { if (total > 0) done.toFloat() / total else 0f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = "Preparing audio... $done/$total",
                        style = MaterialTheme.typography.labelSmall,
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Clear all audio (escape hatch).
                OutlinedButton(
                    onClick = onClearAllAudio,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Text("Clear All Cached Audio")
                }
            }
        }
    }
}

@Composable
private fun WebViewScreen(
    url: String,
    modifier: Modifier = Modifier,
    onSwipeLeft: () -> Unit,
    onSwipeRight: () -> Unit,
    onUrlChanged: (String) -> Unit,
    onInPageLinkClick: (String) -> Unit = {},
) {
    var webView by remember { mutableStateOf<SwipeableWebView?>(null) }

    AndroidView(
        modifier = modifier,
        factory = { context ->
            SwipeableWebView(context).apply {
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: android.webkit.WebView?,
                        request: android.webkit.WebResourceRequest?,
                    ): Boolean {
                        val requestUrl = request?.url?.toString() ?: return false
                        // Let lesson navigation URLs through (they change the week).
                        val lessonDate = ComeFollowMeSchedule.dateFromUrl(requestUrl)
                        if (lessonDate != null) return false
                        // Only handle http/https links from the same domain.
                        if (requestUrl.contains("churchofjesuschrist.org") &&
                            !requestUrl.contains("/study/manual/come-follow-me")
                        ) {
                            onInPageLinkClick(requestUrl)
                            return true // Don't navigate the main WebView.
                        }
                        return false
                    }
                }
                settings.javaScriptEnabled = false
                settings.loadWithOverviewMode = true
                settings.useWideViewPort = true
                loadUrl(url)
                webView = this
                this.onSwipeLeft = onSwipeLeft
                this.onSwipeRight = onSwipeRight
                this.onUrlChanged = onUrlChanged
                startUrlPolling()
            }
        },
        update = {
            it.onSwipeLeft = onSwipeLeft
            it.onSwipeRight = onSwipeRight
            it.onUrlChanged = onUrlChanged
        },
        onRelease = {
            it.stopUrlPolling()
            it.destroy()
        },
    )

    LaunchedEffect(url) {
        webView?.loadUrl(url)
    }
}

class SwipeableWebView(context: Context) : WebView(context) {
    var onSwipeLeft: (() -> Unit)? = null
    var onSwipeRight: (() -> Unit)? = null
    var onUrlChanged: ((String) -> Unit)? = null

    private var startX = 0f
    private var startY = 0f
    private var pollingJob: kotlinx.coroutines.Job? = null

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        when (event.action) {
            android.view.MotionEvent.ACTION_DOWN -> {
                startX = event.x
                startY = event.y
            }
            android.view.MotionEvent.ACTION_UP -> {
                val dx = event.x - startX
                val dy = event.y - startY
                val minSwipeDist = 150f
                if (kotlin.math.abs(dx) > minSwipeDist && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 2) {
                    if (dx > 0) onSwipeRight?.invoke() else onSwipeLeft?.invoke()
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    fun startUrlPolling() {
        pollingJob?.cancel()
        pollingJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
            var lastUrl = this@SwipeableWebView.url ?: ""
            while (true) {
                kotlinx.coroutines.delay(1000)
                val currentUrl = this@SwipeableWebView.url ?: continue
                if (currentUrl != lastUrl) {
                    lastUrl = currentUrl
                    onUrlChanged?.invoke(currentUrl)
                }
            }
        }
    }

    fun stopUrlPolling() {
        pollingJob?.cancel()
        pollingJob = null
    }
}

/**
 * A dismissible side panel that shows an in-page link's content in a WebView.
 * Tap the scrim or close button to dismiss. Does not recurse.
 */
@Composable
private fun SidePanel(
    url: String,
    onDismiss: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.5f))
            .clickable(onClick = onDismiss),
    ) {
        Card(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight(0.9f)
                .fillMaxWidth(0.85f)
                .clickable(enabled = false, indication = null, interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }) {},
            shape = androidx.compose.foundation.shape.RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Link",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = androidx.compose.material.icons.Icons.Default.Close,
                            contentDescription = "Close",
                        )
                    }
                }
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context ->
                        WebView(context).apply {
                            // Block all navigation — only show the initial URL.
                            // User must close and open a new link to see different content.
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: android.webkit.WebView?,
                                    request: android.webkit.WebResourceRequest?,
                                ): Boolean = true // Block everything.
                                override fun doUpdateVisitedHistory(
                                    view: android.webkit.WebView?,
                                    url: String?,
                                    isReload: Boolean,
                                ) { /* Swallow history updates. */ }
                            }
                            settings.loadWithOverviewMode = true
                            settings.useWideViewPort = true
                            loadUrl(url)
                        }
                    },
                )
            }
        }
    }
}