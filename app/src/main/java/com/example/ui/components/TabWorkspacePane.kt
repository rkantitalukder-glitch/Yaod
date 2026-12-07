package com.example.ui.components

import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.R
import com.example.model.LogEntry
import com.example.model.TabUiState
import com.example.model.TabViewOverride
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.CardElevated
import com.example.ui.theme.DangerRed
import com.example.ui.theme.GlassBorder
import com.example.ui.theme.GlassBorderSubtle
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.NeonBlue
import com.example.ui.theme.NeonBlueContainer
import com.example.ui.theme.NeonGreen
import com.example.ui.theme.NeonGreenContainer
import com.example.ui.theme.SurfaceDark
import com.example.ui.theme.TerminalBg
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

@Composable
fun TabWorkspacePane(
    state: TabUiState,
    webView: WebView,
    onToggleTab: () -> Unit,
    onCycleViewOverride: (TabViewOverride) -> Unit,
    modifier: Modifier = Modifier,
) {
    val showBrowser = state.shouldShowBrowser
    val borderColor = when {
        showBrowser && state.isRunning -> NeonBlue.copy(alpha = 0.72f)
        state.isRunning -> NeonGreen.copy(alpha = 0.65f)
        showBrowser -> NeonBlue.copy(alpha = 0.35f)
        else -> GlassBorder
    }

    val pulseTransition = rememberInfiniteTransition(label = "tab_pulse_${state.tabIndex}")
    val dotAlpha by pulseTransition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 750),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "dot_alpha_${state.tabIndex}",
    )

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = SurfaceDark,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Pane Top Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(CardElevated.copy(alpha = 0.85f))
                    .padding(start = 8.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .alpha(if (state.isRunning) dotAlpha else 1f)
                            .background(
                                when {
                                    state.isRunning && showBrowser -> NeonBlue
                                    state.isRunning -> NeonGreen
                                    else -> TextMuted
                                }
                            )
                    )
                    Text(
                        text = "T${state.tabIndex}",
                        style = MaterialTheme.typography.titleSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                        color = TextPrimary,
                    )
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = NeonGreenContainer.copy(alpha = 0.85f),
                    ) {
                        Text(
                            text = "✓${state.taskCount}",
                            style = MaterialTheme.typography.labelSmall,
                            color = NeonGreen,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    val nextOverride = when (state.viewOverride) {
                        TabViewOverride.AUTO -> TabViewOverride.TERMINAL
                        TabViewOverride.TERMINAL -> TabViewOverride.BROWSER
                        TabViewOverride.BROWSER -> TabViewOverride.AUTO
                    }
                    val modeLabel = when (state.viewOverride) {
                        TabViewOverride.AUTO -> if (showBrowser) "MUSE" else "AUTO"
                        TabViewOverride.TERMINAL -> "TERM"
                        TabViewOverride.BROWSER -> "WEB"
                    }
                    Surface(
                        shape = RoundedCornerShape(7.dp),
                        color = if (showBrowser) NeonBlueContainer else NeonGreenContainer,
                        border = BorderStroke(
                            0.7.dp,
                            (if (showBrowser) NeonBlue else NeonGreen).copy(alpha = 0.45f),
                        ),
                        modifier = Modifier
                            .height(32.dp)
                            .clip(RoundedCornerShape(7.dp))
                            .clickable { onCycleViewOverride(nextOverride) }
                            .testTag("tab_${state.tabIndex}_mode_button"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Icon(
                                imageVector = if (showBrowser) Icons.Rounded.Language else Icons.Rounded.Terminal,
                                contentDescription = "Switch view mode",
                                tint = if (showBrowser) NeonBlue else NeonGreen,
                                modifier = Modifier.size(12.dp),
                            )
                            Text(
                                text = modeLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (showBrowser) NeonBlue else NeonGreen,
                            )
                        }
                    }

                    IconButton(
                        onClick = onToggleTab,
                        modifier = Modifier
                            .size(36.dp)
                            .testTag("tab_${state.tabIndex}_toggle_button"),
                    ) {
                        Icon(
                            imageVector = if (state.isRunning) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                            contentDescription = if (state.isRunning) "Stop Tab ${state.tabIndex}" else "Start Tab ${state.tabIndex}",
                            tint = if (state.isRunning) DangerRed else NeonGreen,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            // Step indicator & loading bar
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(SurfaceDark)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = state.currentStep.ifBlank { "idle" },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (showBrowser) NeonBlue else NeonGreen,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = if (showBrowser) "BROWSER" else "META LOG",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                        color = TextMuted,
                    )
                }
                if (state.isPageLoading) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp),
                        color = if (showBrowser) NeonBlue else NeonGreen,
                        trackColor = GlassBorderSubtle,
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(GlassBorderSubtle)
                    )
                }
            }

            // Always-mounted WebView inside Box + conditional Hacker Terminal Overlay on top
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(TerminalBg)
            ) {
                AndroidView(
                    factory = {
                        (webView.parent as? ViewGroup)?.removeView(webView)
                        webView
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .alpha(if (showBrowser) 1f else 0f)
                        .testTag("tab_${state.tabIndex}_webview"),
                )

                if (!showBrowser) {
                    HackerTerminalOverlay(
                        tabIndex = state.tabIndex,
                        isRunning = state.isRunning,
                        currentUrl = state.currentUrl,
                        logs = state.logs,
                        modifier = Modifier
                            .fillMaxSize()
                            // Consume touches on terminal so hidden WebView underneath isn't tapped accidentally
                            .pointerInput(Unit) {},
                    )
                }
            }
        }
    }
}

@Composable
private fun HackerTerminalOverlay(
    tabIndex: Int,
    isRunning: Boolean,
    currentUrl: String,
    logs: List<LogEntry>,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()

    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) {
            listState.animateScrollToItem(logs.lastIndex)
        }
    }

    Column(
        modifier = modifier
            .background(TerminalBg)
            .padding(horizontal = 8.dp, vertical = 6.dp)
    ) {
        // Terminal sub-header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "> ${stringResource(R.string.terminal_header, tabIndex)}",
                style = MaterialTheme.typography.labelSmall,
                color = NeonGreen.copy(alpha = 0.9f),
                fontWeight = FontWeight.Bold,
            )
            if (currentUrl.isNotBlank() && currentUrl != "about:blank") {
                val hostLabel = currentUrl.removePrefix("https://").removePrefix("http://").take(26)
                Text(
                    text = hostLabel,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                    color = TextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.8.dp)
                .background(NeonGreen.copy(alpha = 0.22f))
        )

        if (logs.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.no_logs_yet),
                    style = MaterialTheme.typography.bodySmall,
                    color = NeonGreen.copy(alpha = 0.55f),
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("tab_${tabIndex}_terminal_logs"),
                contentPadding = PaddingValues(top = 6.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(
                    items = logs,
                    key = { "${it.id}_${it.timestamp}_${it.message.hashCode()}" },
                ) { entry ->
                    TerminalLogRow(entry)
                }

                if (isRunning) {
                    item(key = "cursor_footer") {
                        Text(
                            text = "root@meta-t$tabIndex:~# _",
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.sp),
                            color = NeonGreen.copy(alpha = 0.7f),
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TerminalLogRow(entry: LogEntry) {
    val msgLower = entry.message.lowercase()
    val msgColor = when {
        msgLower.contains("fail") || msgLower.contains("error") || msgLower.contains("stopped") -> DangerRed
        msgLower.contains("warn") || msgLower.contains("retry") || msgLower.contains("captcha") || msgLower.contains("checkpoint") -> AmberWarn
        msgLower.contains("muse") || msgLower.contains("otp") || msgLower.contains("temp") -> NeonBlue
        else -> NeonGreen
    }

    Text(
        text = buildAnnotatedString {
            withStyle(SpanStyle(color = TextSecondary.copy(alpha = 0.65f))) {
                append("[${entry.timestamp}] ")
            }
            withStyle(SpanStyle(color = msgColor)) {
                append(entry.message)
            }
        },
        style = MaterialTheme.typography.bodySmall.copy(
            fontSize = 10.5.sp,
            lineHeight = 14.sp,
        ),
    )
}
