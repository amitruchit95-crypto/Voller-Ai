package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.ClosedCaption
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.R
import com.example.data.model.VollerLanguages
import com.example.data.model.VollerVoiceCatalog
import com.example.voice.LiveVoicePhase
import kotlin.math.PI
import kotlin.math.sin

@Composable
fun LiveVoiceScreen(
    voiceId: String,
    speechRate: Double,
    languageCode: String,
    phase: LiveVoicePhase,
    soundLevel: Float,
    partialTranscript: String,
    lastReply: String,
    voiceError: String?,
    onStartListening: () -> Unit,
    onInterruptOrToggle: () -> Unit,
    onSelectLanguage: (String) -> Unit,
    onOpenVoiceSettings: () -> Unit,
    onEndSession: () -> Unit
) {
    val context = LocalContext.current
    var hasMicPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var showCaptions by remember { mutableStateOf(true) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasMicPermission = granted
        if (granted) {
            onStartListening()
        }
    }

    LaunchedEffect(hasMicPermission) {
        if (hasMicPermission && phase == LiveVoicePhase.IDLE) {
            onStartListening()
        } else if (!hasMicPermission) {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    val activeVoice = remember(voiceId) { VollerVoiceCatalog.findById(voiceId) }
    val statusText = when (phase) {
        LiveVoicePhase.LISTENING -> stringResource(R.string.voice_listening)
        LiveVoicePhase.THINKING -> stringResource(R.string.voice_thinking)
        LiveVoicePhase.SPEAKING -> stringResource(R.string.voice_speaking)
        LiveVoicePhase.IDLE -> stringResource(R.string.voice_tap_to_speak)
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            val activeLang = remember(languageCode) { VollerLanguages.findByCode(languageCode) }
            var showLangMenu by remember { mutableStateOf(false) }

            // Top bar with active voice pill, quick language selector & captions toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .clickable(onClick = onOpenVoiceSettings)
                            .testTag("live_voice_settings_pill")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Tune,
                                contentDescription = "Voice settings",
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "${activeVoice.name} • ${String.format("%.2gx", speechRate)}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }

                    Box {
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier
                                .clip(RoundedCornerShape(20.dp))
                                .clickable { showLangMenu = true }
                                .testTag("live_voice_language_pill")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Language,
                                    contentDescription = "Spoken language",
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = activeLang.label.substringBefore(" ("),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                        DropdownMenu(
                            expanded = showLangMenu,
                            onDismissRequest = { showLangMenu = false }
                        ) {
                            VollerLanguages.allLanguages.forEach { lang ->
                                DropdownMenuItem(
                                    text = { Text(lang.label) },
                                    onClick = {
                                        showLangMenu = false
                                        onSelectLanguage(lang.code)
                                    }
                                )
                            }
                        }
                    }
                }

                IconButton(
                    onClick = { showCaptions = !showCaptions },
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.ClosedCaption,
                        contentDescription = "Toggle captions",
                        tint = if (showCaptions) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            if (!hasMicPermission) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.widthIn(max = 320.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.MicOff,
                        contentDescription = null,
                        modifier = Modifier.size(44.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "Microphone access required",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = "Allow microphone access so Voller+ AI can listen and converse with you naturally.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Button(
                        onClick = { permissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("Allow Microphone")
                    }
                }
            } else {
                // Interactive Animated Sound Waves Orb (Tap to Interrupt AI while speaking!)
                Box(
                    modifier = Modifier
                        .size(260.dp)
                        .clip(CircleShape)
                        .clickable { onInterruptOrToggle() }
                        .testTag("live_voice_waveform"),
                    contentAlignment = Alignment.Center
                ) {
                    MonochromeSoundWaveVisualizer(
                        phase = phase,
                        soundLevel = soundLevel,
                        modifier = Modifier.fillMaxSize()
                    )
                }

                Spacer(modifier = Modifier.height(24.dp))

                Text(
                    text = statusText,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )

                if (phase == LiveVoicePhase.SPEAKING) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.voice_tap_to_interrupt),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (showCaptions) {
                    Spacer(modifier = Modifier.height(18.dp))
                    Column(
                        modifier = Modifier
                            .widthIn(max = 520.dp)
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (partialTranscript.isNotBlank()) {
                            Text(
                                text = "\"$partialTranscript\"",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                textAlign = TextAlign.Center,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (lastReply.isNotBlank() && phase != LiveVoicePhase.LISTENING) {
                            Text(
                                text = lastReply,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                if (!voiceError.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = voiceError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center
                    )
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            // Bottom Controls: Primary Mic/Interrupt + End Voice Session
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(28.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .size(68.dp)
                        .clip(CircleShape)
                        .clickable(enabled = hasMicPermission) { onInterruptOrToggle() }
                        .testTag("live_voice_primary_action")
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        val icon = when (phase) {
                            LiveVoicePhase.SPEAKING, LiveVoicePhase.THINKING -> Icons.Filled.Stop
                            LiveVoicePhase.LISTENING -> Icons.Filled.MicOff
                            LiveVoicePhase.IDLE -> Icons.Filled.Mic
                        }
                        Icon(
                            imageVector = icon,
                            contentDescription = "Voice action",
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }

                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .size(68.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onEndSession)
                        .testTag("live_voice_end_button")
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "End live voice",
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MonochromeSoundWaveVisualizer(
    phase: LiveVoicePhase,
    soundLevel: Float,
    modifier: Modifier = Modifier
) {
    val infiniteTransition = rememberInfiniteTransition(label = "voice_wave")
    val wavePhaseState = infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "wave_angle"
    )
    val smoothLevelState = animateFloatAsState(
        targetValue = when (phase) {
            LiveVoicePhase.LISTENING -> soundLevel.coerceIn(0.18f, 1f)
            LiveVoicePhase.SPEAKING -> soundLevel.coerceIn(0.24f, 1f)
            LiveVoicePhase.THINKING -> 0.30f
            LiveVoicePhase.IDLE -> 0.08f
        },
        animationSpec = spring(stiffness = 320f),
        label = "smooth_level"
    )

    val primaryColor = MaterialTheme.colorScheme.primary
    val subtleRingColor = MaterialTheme.colorScheme.outline

    Canvas(modifier = modifier) {
        val wavePhase = wavePhaseState.value
        val smoothLevel = smoothLevelState.value
        val center = Offset(size.width / 2f, size.height / 2f)
        val baseRadius = size.minDimension * 0.28f

        // Concentric pulsing monochrome rings
        for (ring in 1..3) {
            val pulse = (sin(wavePhase + ring * 0.9f) * 0.5f + 0.5f) * smoothLevel
            val radius = baseRadius + (ring * 22f) + (pulse * 20f)
            drawCircle(
                color = subtleRingColor.copy(alpha = (0.38f - ring * 0.09f).coerceAtLeast(0.06f)),
                radius = radius,
                center = center,
                style = Stroke(width = 2.5f)
            )
        }

        // Core dark/light orb backdrop
        drawCircle(
            color = primaryColor.copy(alpha = 0.10f),
            radius = baseRadius * (1.0f + smoothLevel * 0.16f),
            center = center
        )

        // 7 crisp vertical equalizer sound wave bars inside the orb
        val barCount = 7
        val barWidth = size.minDimension * 0.032f
        val barSpacing = barWidth * 1.65f
        val totalWidth = (barCount - 1) * barSpacing
        val startX = center.x - totalWidth / 2f

        for (i in 0 until barCount) {
            val distFromCenter = kotlin.math.abs(i - (barCount - 1) / 2f) / ((barCount - 1) / 2f)
            val envelope = 1f - distFromCenter * 0.55f
            val waveOsc = (sin(wavePhase * 1.8f + i * 0.75f) * 0.5f + 0.5f)
            val barHeight = (size.minDimension * 0.06f) +
                (size.minDimension * 0.30f * envelope * smoothLevel * (0.45f + 0.55f * waveOsc))

            drawRoundRect(
                color = primaryColor,
                topLeft = Offset(startX + i * barSpacing - barWidth / 2f, center.y - barHeight / 2f),
                size = Size(barWidth, barHeight),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f)
            )
        }
    }
}
