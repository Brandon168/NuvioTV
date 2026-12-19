package com.nuvio.tv.ui.screens.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.ui.theme.NuvioTheme
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

private val SeekThumbHeight = 124.dp
private val SeekThumbMinWidth = 164.dp
private val SeekThumbMaxWidth = 256.dp

/**
 * Floating seek preview card anchored horizontally to the active scrub position above the progress bar.
 * Clamped strictly inside the bar's width so it never clips off the left or right screen edges.
 */
@Composable
internal fun SeekThumbnailPreview(
    state: SeekThumbnailUiState,
    durationMs: Long,
    chapters: List<PlayerChapter> = emptyList(),
    showChapterTitle: Boolean = true,
    modifier: Modifier = Modifier
) {
    val previewPosMs = state.positionMs
    val visible = previewPosMs != null && durationMs > 0L

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(animationSpec = tween(110)),
        exit = fadeOut(animationSpec = tween(110)),
        modifier = modifier.fillMaxWidth()
    ) {
        val posMs = previewPosMs ?: return@AnimatedVisibility
        val targetFraction = (posMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        val animatedFraction by animateFloatAsState(
            targetValue = targetFraction,
            animationSpec = tween(70),
            label = "seekThumbFraction"
        )
        val cardWidth = (SeekThumbHeight * state.aspectRatio).coerceIn(SeekThumbMinWidth, SeekThumbMaxWidth)
        val cardShape = RoundedCornerShape(10.dp)
        val chapterName = remember(chapters, posMs, showChapterTitle) {
            if (!showChapterTitle || chapters.isEmpty()) null
            else chapters.getOrNull(PlayerChapters.indexAt(chapters, posMs))?.let { chapter ->
                chapter.title?.takeIf { it.isNotBlank() }
            }
        }
        val bitmap = state.bitmap?.takeIf { !it.isRecycled }
        val imageBitmap = remember(bitmap) { bitmap?.asImageBitmap() }
        val showImageFrame = imageBitmap != null
        val effectiveWidth = if (showImageFrame) cardWidth else 180.dp

        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val density = LocalDensity.current
                val maxWidthPx = with(density) { maxWidth.toPx() }
                val itemWidthPx = with(density) { effectiveWidth.toPx() }
                val rawLeftPx = maxWidthPx * animatedFraction - itemWidthPx / 2f
                val clampedLeftPx = rawLeftPx.coerceIn(0f, (maxWidthPx - itemWidthPx).coerceAtLeast(0f))

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .offset { IntOffset(clampedLeftPx.roundToInt(), 0) }
                        .width(effectiveWidth)
                ) {
                    if (showImageFrame && imageBitmap != null) {
                        Box(
                            modifier = Modifier
                                .width(cardWidth)
                                .height(SeekThumbHeight)
                                .clip(cardShape)
                                .background(Color(0xE6101216))
                                .border(
                                    width = 1.5.dp,
                                    color = Color.White.copy(alpha = 0.85f),
                                    shape = cardShape
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Image(
                                bitmap = imageBitmap,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(40.dp)
                                    .align(Alignment.BottomCenter)
                                    .background(
                                        Brush.verticalGradient(
                                            colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.82f))
                                        )
                                    )
                            )

                            if (state.isLoading) {
                                CircularProgressIndicator(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(6.dp)
                                        .size(10.dp),
                                    strokeWidth = 1.5.dp,
                                    color = Color.White.copy(alpha = 0.75f)
                                )
                            }

                            // Timestamp (+ optional chapter name) anchored neatly at bottom of the preview frame.
                            Text(
                                text = buildAnnotatedString {
                                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                                        append(formatSeekPreviewTime(posMs))
                                    }
                                    if (chapterName != null) {
                                        append(" · ")
                                        withStyle(SpanStyle(color = NuvioTheme.colors.Secondary)) {
                                            append(chapterName)
                                        }
                                    }
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .widthIn(max = cardWidth - 12.dp)
                                    .padding(horizontal = 8.dp, vertical = 5.dp)
                            )
                        }
                    } else {
                        // Compact timestamp pill when no frame is ready yet (quick taps) or stream cannot decode.
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xE6101216))
                                .border(
                                    width = 1.dp,
                                    color = Color.White.copy(alpha = 0.55f),
                                    shape = RoundedCornerShape(8.dp)
                                )
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (state.isLoading) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(10.dp),
                                        strokeWidth = 1.5.dp,
                                        color = Color.White.copy(alpha = 0.7f)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                }
                                Text(
                                    text = buildAnnotatedString {
                                        withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                                            append(formatSeekPreviewTime(posMs))
                                        }
                                        if (chapterName != null) {
                                            append(" · ")
                                            withStyle(SpanStyle(color = NuvioTheme.colors.Secondary)) {
                                                append(chapterName)
                                            }
                                        }
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.widthIn(max = 152.dp)
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                }
            }
        }
    }
}

internal fun formatSeekPreviewTime(positionMs: Long): String {
    val safeMs = positionMs.coerceAtLeast(0L)
    val totalSeconds = TimeUnit.MILLISECONDS.toSeconds(safeMs)
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%d:%02d", minutes, seconds)
    }
}
