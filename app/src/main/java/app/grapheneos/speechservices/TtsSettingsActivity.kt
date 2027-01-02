package app.grapheneos.speechservices

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.plus
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.grapheneos.speechservices.tts.PreviewControls
import app.grapheneos.speechservices.tts.RuneVoxVoice
import app.grapheneos.speechservices.tts.VoicePreferences
import app.grapheneos.speechservices.tts.VoicePreviewPlayer
import app.grapheneos.speechservices.tts.defaultVoiceForLocaleKey
import app.grapheneos.speechservices.tts.multiVoiceLocaleKeys
import app.grapheneos.speechservices.tts.singleVoices
import app.grapheneos.speechservices.tts.voicesForLocaleKey
import app.grapheneos.speechservices.ui.theme.SpeechServicesTheme
import java.util.Locale

/**
 * Engine settings screen launched from Android's Text-to-speech output settings.
 *
 * Allows users to preview all 19 bundled RuneVox voices and choose their preferred default voice
 * for multi-voice regions.
 */
class TtsSettingsActivity : ComponentActivity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var previewPlayer: VoicePreviewPlayer? = null
    private var activePreviewToken: Long = VoicePreviewPlayer.INVALID_TOKEN
    private var playingVoiceName by mutableStateOf<String?>(null)
    private var previewErrorSeq by mutableIntStateOf(0)

    private var customVoicesByLocaleKey by mutableStateOf<Map<String, RuneVoxVoice>>(emptyMap())

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        previewPlayer = VoicePreviewPlayer(applicationContext)

        setContent {
            SpeechServicesTheme {
                TtsSettingsScreen(
                    customVoicesByLocaleKey = customVoicesByLocaleKey,
                    playingVoiceName = playingVoiceName,
                    previewErrorSeq = previewErrorSeq,
                    onNavigateUp = { finish() },
                    onSelectVoice = { voice -> selectVoice(voice) },
                    onTogglePreview = { voice -> togglePreview(voice) },
                    onResetDefaults = { resetDefaults() },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSelections()
    }

    override fun onStop() {
        super.onStop()
        activePreviewToken = VoicePreviewPlayer.INVALID_TOKEN
        playingVoiceName = null
        previewPlayer?.releaseEngine()
    }

    override fun onDestroy() {
        activePreviewToken = VoicePreviewPlayer.INVALID_TOKEN
        playingVoiceName = null
        previewPlayer?.close()
        previewPlayer = null
        super.onDestroy()
    }

    private fun refreshSelections() {
        customVoicesByLocaleKey = VoicePreferences.getCustomVoices(this)
    }

    private fun selectVoice(voice: RuneVoxVoice) {
        VoicePreferences.setPreferredVoice(this, voice)
        refreshSelections()
    }

    private fun resetDefaults() {
        stopPreview()
        VoicePreferences.clearAll(this)
        refreshSelections()
    }

    private fun togglePreview(voice: RuneVoxVoice) {
        if (playingVoiceName == voice.voiceName) {
            stopPreview()
            return
        }
        val player = previewPlayer ?: return
        val sampleText = getString(
            R.string.tts_sample_text,
            voice.locale.getDisplayName(Locale.ENGLISH),
        )
        val token = player.play(
            voice = voice,
            text = sampleText,
            readControls = ::readSystemPreviewControls,
            onFinished = { finishedToken, outcome ->
                mainHandler.post {
                    if (!isDestroyed && activePreviewToken == finishedToken) {
                        activePreviewToken = VoicePreviewPlayer.INVALID_TOKEN
                        playingVoiceName = null
                        if (outcome == VoicePreviewPlayer.Outcome.FAILED) {
                            previewErrorSeq++
                        }
                    }
                }
            },
        )
        if (token == VoicePreviewPlayer.INVALID_TOKEN) {
            activePreviewToken = VoicePreviewPlayer.INVALID_TOKEN
            playingVoiceName = null
            previewErrorSeq++
        } else {
            activePreviewToken = token
            playingVoiceName = voice.voiceName
        }
    }

    private fun stopPreview() {
        activePreviewToken = VoicePreviewPlayer.INVALID_TOKEN
        playingVoiceName = null
        previewPlayer?.stop()
    }

    private fun readSystemPreviewControls(): PreviewControls = PreviewControls(
        speed = readSystemTtsScale(
            Settings.Secure.TTS_DEFAULT_RATE,
            MIN_PREVIEW_RATE,
            MAX_PREVIEW_RATE,
        ),
        pitch = readSystemTtsScale(
            Settings.Secure.TTS_DEFAULT_PITCH,
            MIN_PREVIEW_PITCH,
            MAX_PREVIEW_PITCH,
        ),
    )

    private fun readSystemTtsScale(settingName: String, min: Float, max: Float): Float {
        val raw = Settings.Secure.getInt(contentResolver, settingName, DEFAULT_TTS_PERCENT)
        return (raw / PERCENT_DIVISOR).coerceIn(min, max)
    }

    companion object {
        private const val DEFAULT_TTS_PERCENT = 100
        private const val PERCENT_DIVISOR = 100f
        private const val MIN_PREVIEW_RATE = 0.1f
        private const val MAX_PREVIEW_RATE = 6.0f
        private const val MIN_PREVIEW_PITCH = 0.25f
        private const val MAX_PREVIEW_PITCH = 4.0f
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TtsSettingsScreen(
    customVoicesByLocaleKey: Map<String, RuneVoxVoice>,
    playingVoiceName: String?,
    previewErrorSeq: Int,
    onNavigateUp: () -> Unit,
    onSelectVoice: (RuneVoxVoice) -> Unit,
    onTogglePreview: (RuneVoxVoice) -> Unit,
    onResetDefaults: () -> Unit,
) {
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val snackbarHostState = remember { SnackbarHostState() }
    val previewFailedMessage = stringResource(R.string.tts_settings_preview_failed)
    LaunchedEffect(previewErrorSeq) {
        if (previewErrorSeq > 0) {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(previewFailedMessage)
        }
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.tts_settings_title),
                        modifier = Modifier.semantics { heading() },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateUp) {
                        Icon(
                            painter = painterResource(R.drawable.ic_arrow_back),
                            contentDescription = stringResource(R.string.tts_settings_navigate_up),
                        )
                    }
                },
                actions = {
                    if (customVoicesByLocaleKey.isNotEmpty()) {
                        TextButton(onClick = onResetDefaults) {
                            Text(text = stringResource(R.string.tts_settings_reset))
                        }
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            item(key = "hint") {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.tts_settings_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }

            for (localeKey in multiVoiceLocaleKeys) {
                item(key = "section_$localeKey") {
                    val voices = voicesForLocaleKey(localeKey)
                    val selected = customVoicesByLocaleKey[localeKey]
                        ?: checkNotNull(defaultVoiceForLocaleKey(localeKey))
                    SelectableVoiceGroup(
                        title = voices.first().locale.getDisplayName(Locale.ENGLISH),
                        voices = voices,
                        selectedVoice = selected,
                        playingVoiceName = playingVoiceName,
                        onSelectVoice = onSelectVoice,
                        onTogglePreview = onTogglePreview,
                    )
                }
            }

            item(key = "section_other") {
                PreviewOnlyVoiceGroup(
                    title = stringResource(R.string.tts_settings_section_other),
                    voices = singleVoices,
                    playingVoiceName = playingVoiceName,
                    onTogglePreview = onTogglePreview,
                )
            }
        }
    }
}

@Composable
private fun SelectableVoiceGroup(
    title: String,
    voices: List<RuneVoxVoice>,
    selectedVoice: RuneVoxVoice,
    playingVoiceName: String?,
    onSelectVoice: (RuneVoxVoice) -> Unit,
    onTogglePreview: (RuneVoxVoice) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .padding(horizontal = 4.dp)
                .semantics { heading() },
        )
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.selectableGroup()) {
                voices.forEachIndexed { index, voice ->
                    if (index > 0) {
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 16.dp),
                            color = MaterialTheme.colorScheme.outlineVariant,
                        )
                    }
                    val isBuiltInDefault = voice == defaultVoiceForLocaleKey(voice.localeKey)
                    val defaultBadge = stringResource(R.string.tts_settings_default_badge)
                    val subtitle = if (isBuiltInDefault) {
                        "$defaultBadge · ${voice.voiceName}"
                    } else {
                        voice.voiceName
                    }
                    SelectableVoiceRow(
                        label = voice.displayLabel,
                        subtitle = subtitle,
                        previewLabel = "$title, ${voice.displayLabel}",
                        selected = voice == selectedVoice,
                        isPlaying = playingVoiceName == voice.voiceName,
                        onSelect = { onSelectVoice(voice) },
                        onTogglePreview = { onTogglePreview(voice) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SelectableVoiceRow(
    label: String,
    subtitle: String,
    previewLabel: String,
    selected: Boolean,
    isPlaying: Boolean,
    onSelect: () -> Unit,
    onTogglePreview: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .selectable(
                    selected = selected,
                    onClick = onSelect,
                    role = Role.RadioButton,
                )
                .padding(start = 16.dp, top = 14.dp, bottom = 14.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        PreviewButton(
            voiceLabel = previewLabel,
            isPlaying = isPlaying,
            onToggle = onTogglePreview,
        )
    }
}

@Composable
private fun PreviewOnlyVoiceGroup(
    title: String,
    voices: List<RuneVoxVoice>,
    playingVoiceName: String?,
    onTogglePreview: (RuneVoxVoice) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .padding(horizontal = 4.dp)
                .semantics { heading() },
        )
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column {
                voices.forEachIndexed { index, voice ->
                    if (index > 0) {
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 16.dp),
                            color = MaterialTheme.colorScheme.outlineVariant,
                        )
                    }
                    val localeLabel = voice.locale.getDisplayName(Locale.ENGLISH)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 20.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .semantics(mergeDescendants = true) {},
                        ) {
                            Text(
                                text = localeLabel,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "${voice.displayLabel} · ${voice.voiceName}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        PreviewButton(
                            voiceLabel = localeLabel,
                            isPlaying = playingVoiceName == voice.voiceName,
                            onToggle = { onTogglePreview(voice) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PreviewButton(voiceLabel: String, isPlaying: Boolean, onToggle: () -> Unit) {
    val actionLabel = stringResource(
        if (isPlaying) R.string.tts_settings_stop_preview else R.string.tts_settings_play_preview,
    )
    FilledTonalIconButton(
        onClick = onToggle,
        // Change only the action label while playing. TalkBack announces a changed description, and
        // that speech would take audio focus and stop the preview.
        modifier = Modifier.semantics { onClick(label = actionLabel, action = null) },
        colors = if (isPlaying) {
            IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            )
        } else {
            IconButtonDefaults.filledTonalIconButtonColors()
        },
    ) {
        Icon(
            painter = painterResource(
                if (isPlaying) R.drawable.ic_stop else R.drawable.ic_play_arrow,
            ),
            contentDescription = stringResource(R.string.tts_settings_preview_voice, voiceLabel),
        )
    }
}
