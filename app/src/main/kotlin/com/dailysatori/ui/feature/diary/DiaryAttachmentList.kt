package com.dailysatori.ui.feature.diary

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import com.dailysatori.core.recording.DiaryPlaybackLoudness
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.core.content.ContextCompat
import com.dailysatori.data.repository.DiaryAttachmentProcessingStatus
import com.dailysatori.shared.db.Diary_attachment
import com.dailysatori.service.diary.TranscriptionErrorCode
import com.dailysatori.service.i18n.I18nService
import org.koin.compose.koinInject
import com.dailysatori.ui.theme.*
import kotlinx.coroutines.delay

@Composable
fun DiaryAttachmentList(
    attachments: List<Diary_attachment>,
    modifier: Modifier = Modifier,
    onDelete: ((Diary_attachment) -> Unit)? = null,
    onRetryTranscription: ((Long) -> Unit)? = null,
    compact: Boolean = false,
    onOpenTranscript: ((Diary_attachment, Boolean) -> Unit)? = null,
) {
    val displayableAttachments = attachments.filterNot {
        it.kind == "image" || (it.kind == "audio" &&
            it.local_path.isBlank() &&
            it.transcript_status != DiaryAttachmentProcessingStatus.failed)
    }
    if (displayableAttachments.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    val visible = if (expanded) displayableAttachments else displayableAttachments.take(2)
    Column(modifier = modifier.fillMaxWidth()) {
        visible.forEach { attachment ->
            DiaryAttachmentRow(
                attachment = attachment,
                onDelete = onDelete,
                onRetryTranscription = onRetryTranscription,
                compact = compact,
                onOpenTranscript = onOpenTranscript,
            )
        }
        if (displayableAttachments.size > 2) {
            TextButton(onClick = { expanded = !expanded }) {
                Text(if (expanded) "收起附件" else "查看全部 ${displayableAttachments.size} 个附件")
            }
        }
    }
}

@Composable
private fun DiaryAttachmentRow(
    attachment: Diary_attachment,
    onDelete: ((Diary_attachment) -> Unit)?,
    onRetryTranscription: ((Long) -> Unit)?,
    compact: Boolean,
    onOpenTranscript: ((Diary_attachment, Boolean) -> Unit)?,
) {
    Column(
        modifier = Modifier.fillMaxWidth().heightIn(min = Height.listItem).padding(vertical = Spacing.xs),
    ) {
        if (!compact || attachment.kind != "audio" || attachment.local_path.isBlank()) Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val icon = when (attachment.kind) {
                "audio" -> Icons.Default.Audiotrack
                "video" -> Icons.Default.Videocam
                "image" -> Icons.Default.Image
                else -> Icons.Default.AttachFile
            }
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    attachment.display_name.ifBlank { attachment.local_path.substringAfterLast('/') },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    attachmentStatus(attachment),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (
                        attachment.transcript_status == DiaryAttachmentProcessingStatus.failed ||
                        attachment.knowledge_status == DiaryAttachmentProcessingStatus.failed
                    ) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            onDelete?.let { delete ->
                IconButton(onClick = { delete(attachment) }) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = if (attachment.kind == "audio") "删除录音" else "删除附件",
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
        if (attachment.kind == "audio" && attachment.transcript.isNotBlank() && onOpenTranscript != null) {
            val i18n: I18nService = koinInject()
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                TextButton(onClick = { onOpenTranscript(attachment, true) },
                    enabled = attachment.transcript_status == DiaryAttachmentProcessingStatus.completed) {
                    Text(i18n.t("diary_polish.action"))
                }
                TextButton(onClick = { onOpenTranscript(attachment, false) }) {
                    Text(i18n.t("diary_polish.original"))
                }
            }
        }
        if (attachment.kind == "audio" && attachment.local_path.isNotBlank()) {
            DiaryAudioPlaybackButton(
                path = attachment.local_path,
                recordedDurationMs = attachment.duration_ms,
                compact = compact,
                status = attachmentStatus(attachment, includeKnowledgeStatus = !compact),
                onRetry = if (attachment.transcript_status == DiaryAttachmentProcessingStatus.failed) {
                    onRetryTranscription?.let { retry -> { retry(attachment.id) } }
                } else null,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DiaryAudioPlaybackButton(
    path: String,
    recordedDurationMs: Long,
    compact: Boolean = false,
    status: String? = null,
    onRetry: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    var isPrepared by remember(path) { mutableStateOf(false) }
    var isPreparing by remember(path) { mutableStateOf(false) }
    var isPlaying by remember(path) { mutableStateOf(false) }
    var isDragging by remember(path) { mutableStateOf(false) }
    var positionMs by remember(path) { mutableStateOf(0) }
    var durationMs by remember(path) { mutableStateOf(recordedDurationMs.coerceAtLeast(0).toInt()) }
    var interruptionMessage by remember(path) { mutableStateOf<String?>(null) }
    val playbackAudioAttributes = remember {
        AudioAttributes.Builder()
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .build()
    }
    val player = remember(path) {
        MediaPlayer().apply {
            setAudioAttributes(playbackAudioAttributes)
        }
    }
    val loudness = remember(player) { DiaryPlaybackLoudness() }
    val audioManager = remember(context) { context.getSystemService(AudioManager::class.java) }
    val focusRequest = remember(player) {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(playbackAudioAttributes)
            .setOnAudioFocusChangeListener { change ->
                if (change < 0 && isPlaying) {
                    runCatching { player.pause() }
                    loudness.release()
                    isPlaying = false
                    interruptionMessage = "播放被其他音频暂停"
                }
            }
            .build()
    }
    fun abandonAudioFocus() {
        audioManager.abandonAudioFocusRequest(focusRequest)
    }
    fun startWithAudioFocus(target: MediaPlayer) {
        if (audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            interruptionMessage = null
            target.setVolume(1f, 1f)
            loudness.attach(target.audioSessionId)
            target.start()
            isPlaying = true
        } else {
            interruptionMessage = "其他应用正在使用音频，暂时无法播放"
        }
    }
    DisposableEffect(player) {
        val noisyReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && isPlaying) {
                    runCatching { player.pause() }
                    loudness.release()
                    isPlaying = false
                    interruptionMessage = "耳机已断开，播放已暂停"
                    abandonAudioFocus()
                }
            }
        }
        ContextCompat.registerReceiver(
            context,
            noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        player.setOnPreparedListener {
            isPrepared = true
            isPreparing = false
            durationMs = it.duration.coerceAtLeast(0)
            startWithAudioFocus(it)
        }
        player.setOnSeekCompleteListener { positionMs = it.currentPosition }
        player.setOnCompletionListener {
            loudness.release()
            positionMs = durationMs
            isPlaying = false
            abandonAudioFocus()
        }
        player.setOnErrorListener { _, _, _ ->
            loudness.release()
            abandonAudioFocus()
            isPrepared = false
            isPreparing = false
            isPlaying = false
            runCatching { player.reset() }
            true
        }
        onDispose {
            context.unregisterReceiver(noisyReceiver)
            abandonAudioFocus()
            loudness.release()
            player.release()
        }
    }
    LaunchedEffect(isPlaying, player) {
        while (isPlaying) {
            if (!isDragging) positionMs = runCatching { player.currentPosition }.getOrDefault(positionMs)
            delay(250)
        }
    }
    val sliderEnabled = isPrepared && durationMs > 0
    val sliderValue = positionMs.coerceIn(0, durationMs.coerceAtLeast(0)).toFloat()
    val sliderValueRange = 0f..durationMs.coerceAtLeast(1).toFloat()
    val onSliderValueChange: (Float) -> Unit = {
        isDragging = true
        positionMs = it.toInt()
    }
    val onSliderValueChangeFinished: () -> Unit = {
        if (isPrepared) player.seekTo(positionMs)
        isDragging = false
    }
    val playbackIconButtonColors = if (compact) IconButtonDefaults.iconButtonColors(
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) else IconButtonDefaults.iconButtonColors()
    Column {
        Row(
            modifier = if (compact) Modifier.fillMaxWidth() else Modifier,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                enabled = !isPreparing,
                colors = playbackIconButtonColors,
                onClick = {
                    when {
                        isPlaying -> {
                            player.pause()
                            loudness.release()
                            isPlaying = false
                            interruptionMessage = null
                            abandonAudioFocus()
                        }
                        isPrepared -> {
                            if (durationMs > 0 && positionMs >= durationMs) player.seekTo(0)
                            startWithAudioFocus(player)
                        }
                        else -> runCatching {
                            interruptionMessage = null
                            isPreparing = true
                            loudness.release()
                            player.reset()
                            player.setAudioAttributes(playbackAudioAttributes)
                            player.setDataSource(path)
                            player.prepareAsync()
                        }.onFailure { isPreparing = false }
                    }
                },
            ) {
                Icon(
                    imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = if (isPlaying) "暂停录音" else "播放录音",
                )
            }
            if (!compact) Text(formatPlaybackTime(positionMs), style = MaterialTheme.typography.labelSmall)
            if (compact) {
                val compactSliderColors = SliderDefaults.colors(
                    thumbColor = MaterialTheme.colorScheme.primary,
                    activeTrackColor = MaterialTheme.colorScheme.primary,
                    inactiveTrackColor = MaterialTheme.colorScheme.outlineVariant,
                    disabledThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    disabledActiveTrackColor = MaterialTheme.colorScheme.outlineVariant,
                    disabledInactiveTrackColor = MaterialTheme.colorScheme.outlineVariant,
                )
                Slider(
                    value = sliderValue,
                    onValueChange = onSliderValueChange,
                    onValueChangeFinished = onSliderValueChangeFinished,
                    valueRange = sliderValueRange,
                    enabled = sliderEnabled,
                    modifier = Modifier.weight(1f).heightIn(min = Height.touchTarget),
                    colors = compactSliderColors,
                    thumb = {
                        CompactPlaybackThumb(
                            color = if (sliderEnabled) compactSliderColors.thumbColor
                            else compactSliderColors.disabledThumbColor,
                        )
                    },
                    track = { state ->
                        CompactPlaybackTrack(
                            fraction = state.coercedValueAsFraction,
                            activeColor = if (sliderEnabled) compactSliderColors.activeTrackColor
                            else compactSliderColors.disabledActiveTrackColor,
                            restColor = if (sliderEnabled) compactSliderColors.inactiveTrackColor
                            else compactSliderColors.disabledInactiveTrackColor,
                        )
                    },
                )
            } else {
                Slider(
                    value = sliderValue,
                    onValueChange = onSliderValueChange,
                    onValueChangeFinished = onSliderValueChangeFinished,
                    valueRange = sliderValueRange,
                    enabled = sliderEnabled,
                    modifier = Modifier.weight(1f),
                    colors = SliderDefaults.colors(
                        thumbColor = MaterialTheme.colorScheme.primary,
                        activeTrackColor = MaterialTheme.colorScheme.primary,
                        inactiveTrackColor = MaterialTheme.colorScheme.outline,
                    ),
                )
            }
            Text(
                formatPlaybackTime(durationMs),
                style = MaterialTheme.typography.labelSmall,
                color = if (compact) MaterialTheme.colorScheme.onSurfaceVariant else Color.Unspecified,
                modifier = if (compact) Modifier.padding(start = Spacing.s) else Modifier,
            )
            onRetry?.let { retry ->
                IconButton(onClick = retry, colors = playbackIconButtonColors) {
                    Icon(
                        Icons.Default.Sync,
                        contentDescription = "重新转写",
                        modifier = Modifier.size(IconSize.l),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
        if (compact && status != null) Text(status, maxLines = 2, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = Spacing.xxs))
        interruptionMessage?.let {
            Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun CompactPlaybackThumb(color: Color) {
    Box(
        modifier = Modifier
            .width(Spacing.s + Spacing.xxs)
            .height(Height.touchTarget),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(Spacing.s + Spacing.xxs)
                .background(color, CircleShape),
        )
    }
}

@Composable
private fun CompactPlaybackTrack(fraction: Float, activeColor: Color, restColor: Color) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(Spacing.xxs)
            .clip(CircleShape)
            .background(restColor),
    ) {
        if (fraction > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction.coerceIn(0f, 1f))
                    .fillMaxHeight()
                    .clip(CircleShape)
                    .background(activeColor),
            )
        }
    }
}

private fun formatPlaybackTime(milliseconds: Int): String {
    val totalSeconds = milliseconds.coerceAtLeast(0) / 1_000
    return "%02d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}

private fun attachmentStatus(attachment: Diary_attachment, includeKnowledgeStatus: Boolean = true): String = when {
    attachment.error_message.startsWith("recording_") -> "录音失败"
    attachment.transcript_status == DiaryAttachmentProcessingStatus.failed ->
        transcriptionErrorText(attachment.error_message)
    attachment.transcript_status == DiaryAttachmentProcessingStatus.processing -> "正在转写"
    includeKnowledgeStatus && attachment.knowledge_status == DiaryAttachmentProcessingStatus.completed -> "已加入知识库"
    attachment.transcript_status == DiaryAttachmentProcessingStatus.completed -> "已转写"
    attachment.transcript_status == DiaryAttachmentProcessingStatus.queued -> "等待转写"
    else -> "附件"
}

internal fun transcriptionErrorText(errorCode: String): String = when (errorCode) {
    TranscriptionErrorCode.NO_SUPPORTED_CONFIG -> "未配置支持语音转写的服务"
    TranscriptionErrorCode.CONFIG_INVALID -> "语音转写服务配置不完整"
    TranscriptionErrorCode.AUTH_FAILED -> "转写服务认证失败"
    TranscriptionErrorCode.MODEL_UNSUPPORTED -> "当前模型不支持音频转写"
    TranscriptionErrorCode.AUDIO_EMPTY -> "录音文件为空，无法转写"
    TranscriptionErrorCode.AUDIO_TOO_LARGE -> "录音文件过大，暂时无法转写"
    TranscriptionErrorCode.REQUEST_REJECTED -> "转写请求被服务拒绝"
    TranscriptionErrorCode.SERVICE_UNAVAILABLE -> "转写服务暂时不可用，可重试"
    TranscriptionErrorCode.AUDIO_DECODE_FAILED -> "无法读取音频文件，请检查格式"
    TranscriptionErrorCode.LOCAL_MODEL_DOWNLOAD_FAILED -> "本地转写模型下载失败，请重试"
    TranscriptionErrorCode.LOCAL_MODEL_CORRUPT -> "本地转写模型校验失败，请重试"
    TranscriptionErrorCode.LOCAL_ENGINE_FAILED -> "本机暂不可用本地语音引擎"
    TranscriptionErrorCode.LOCAL_ROUTE_UNAVAILABLE -> "本地转写任务缺少路由信息，已安全停止"
    TranscriptionErrorCode.MANUAL_RETRY_REQUIRED -> "历史转写任务缺少明确路由，已保留音频，请按当前语音设置手动重试"
    TranscriptionErrorCode.LOCAL_NO_SPEECH -> "未识别到清晰语音，请靠近麦克风说话后重新录音"
    else -> "转写失败，可重试"
}
