package com.deepcook.app.feature.cooking

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** The floating voice assistant shares one path for microphone taps and wake-word activation. */
enum class AssistantPhase { Hidden, Greeting, Listening, Recognizing, Answering, Failed }

/** A centered orb becomes a transcript capsule without blocking the recipe underneath. */
@Composable
fun AssistantPanel(
    phase: AssistantPhase,
    level: Float,
    transcript: String,
    question: String,
    answer: String,
    thinking: Boolean,
    error: String?,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onType: () -> Unit,
    onAnswer: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
        AnimatedVisibility(
            visible = phase != AssistantPhase.Hidden,
            enter = slideInVertically(tween(220)) { it / 2 } + fadeIn(tween(180)),
            exit = slideOutVertically(tween(160)) { it / 2 } + fadeOut(tween(160)),
        ) {
            AssistantCapsule(phase, level, transcript, question, answer, thinking, error,
                onCancel, onRetry, onType, onAnswer)
        }
    }
}

@Composable
private fun AssistantCapsule(
    phase: AssistantPhase,
    level: Float,
    transcript: String,
    question: String,
    answer: String,
    thinking: Boolean,
    error: String?,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onType: () -> Unit,
    onAnswer: () -> Unit,
) {
    val ink = Color(0xFF16130D)
    val paper = Color(0xFFFFFBF4)
    val listening = phase == AssistantPhase.Greeting || phase == AssistantPhase.Listening
    val display = when (phase) {
        AssistantPhase.Greeting, AssistantPhase.Listening -> transcript
        AssistantPhase.Recognizing -> transcript.ifBlank { "正在整理…" }
        AssistantPhase.Answering -> answer.ifBlank { if (thinking) "正在想…" else question }
        AssistantPhase.Failed -> error ?: "没有听清，再说一次"
        AssistantPhase.Hidden -> ""
    }
    val expanded = display.isNotBlank()
    val motion = rememberInfiniteTransition(label = "assistant-orb")
    val breath by motion.animateFloat(
        initialValue = .94f,
        targetValue = 1.04f,
        animationSpec = infiniteRepeatable(tween(1400), RepeatMode.Reverse),
        label = "breathing",
    )
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val textStyle = MaterialTheme.typography.bodyMedium
    val textWidth = with(density) { measurer.measure(display, textStyle, maxLines = 1).size.width.toDp() }
    BoxWithConstraints(Modifier.widthIn(max = 520.dp).fillMaxWidth().padding(horizontal = 20.dp)) {
        val extra = if (phase == AssistantPhase.Failed) 220.dp else 124.dp
        val width by animateDpAsState(
            targetValue = if (expanded) (textWidth + extra).coerceIn(180.dp.coerceAtMost(maxWidth), maxWidth) else 64.dp,
            animationSpec = tween(360),
            label = "orb-to-capsule",
        )
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                when {
                    listening && !expanded -> "小厨在听，说吧"
                    listening -> "正在听 · 说完自动发送"
                    phase == AssistantPhase.Recognizing -> "正在整理识别结果"
                    phase == AssistantPhase.Answering && answer.isNotBlank() -> "点击查看完整回复"
                    phase == AssistantPhase.Failed -> "再试一次，或改用文字"
                    else -> "小厨正在想…"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(10.dp))
            Surface(
                modifier = Modifier.width(width).heightIn(min = 64.dp)
                    .scale(if (listening && !expanded) breath else 1f)
                    .testTag("cooking-assistant-capsule")
                    .then(if (!expanded) Modifier.clickable(onClickLabel = "取消语音对话", onClick = onCancel) else Modifier),
                shape = RoundedCornerShape(32.dp),
                color = ink,
                contentColor = paper,
                shadowElevation = 8.dp,
            ) {
                Row(
                    Modifier.padding(horizontal = if (expanded) 12.dp else 20.dp, vertical = 8.dp).heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (phase == AssistantPhase.Recognizing || (phase == AssistantPhase.Answering && thinking)) {
                        CircularProgressIndicator(Modifier.size(24.dp), color = paper, strokeWidth = 2.dp)
                    } else {
                        Row(
                            Modifier.size(24.dp).semantics { contentDescription = if (listening) "小厨正在听" else "小厨" },
                            horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            repeat(3) { index ->
                                val height = if (listening && expanded) {
                                    (6 + level.coerceIn(0f, 1f) * if (index == 1) 18 else 12).dp
                                } else 6.dp
                                Surface(Modifier.width(3.dp).height(height), shape = RoundedCornerShape(2.dp), color = paper) {}
                            }
                        }
                    }
                    if (expanded) {
                        val scroll = rememberScrollState()
                        LaunchedEffect(display, scroll.maxValue) {
                            if (listening) scroll.scrollTo(scroll.maxValue)
                        }
                        Text(
                            display,
                            modifier = Modifier.weight(1f)
                                .semantics { liveRegion = LiveRegionMode.Polite }
                                .then(when {
                                    listening -> Modifier.horizontalScroll(scroll)
                                    phase == AssistantPhase.Answering -> Modifier.clickable(onClickLabel = "查看完整对话", onClick = onAnswer)
                                    else -> Modifier
                                }),
                            style = textStyle,
                            maxLines = 1,
                            overflow = if (listening) TextOverflow.Clip else TextOverflow.Ellipsis,
                        )
                        if (phase == AssistantPhase.Failed) {
                            IconButton(onClick = onRetry) { Icon(Icons.Rounded.Refresh, "再说一次", tint = paper) }
                            IconButton(onClick = onType) { Icon(Icons.Rounded.Keyboard, "改用文字输入", tint = paper) }
                        }
                        IconButton(onClick = onCancel) { Icon(Icons.Rounded.Close, "关闭小厨", tint = paper) }
                    }
                }
            }
        }
    }
}
