package app.windbro

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * Exact Windscribe slider-captcha geometry (same semantics as the
 * original client that worked): the scene is [SPACE_WIDTH] units wide,
 * scale = 221 / background.width, scene height = background.height *
 * scale. The piece is drawn at (x0, top * scale) with size
 * (piece.width * scale, piece.height * scale) scene units, where top
 * is in original bitmap pixels. x0 is clamped to
 * [0, 221 - piece.width * scale]. The submitted solution is
 * round(x0 / scale) — original bitmap pixels, NOT scene units — while
 * trailX is rounded x0 (scene units) and trailY is the touch y in
 * scene units.
 */
class CaptchaGeometry(
    backgroundWidth: Int,
    backgroundHeight: Int,
    pieceWidth: Int,
    pieceHeight: Int,
    top: Int,
) {
    val scale: Float = SPACE_WIDTH / backgroundWidth.coerceAtLeast(1).toFloat()
    val sceneHeight: Float = backgroundHeight * scale
    val pieceWidthUnits: Float = pieceWidth * scale
    val pieceHeightUnits: Float = pieceHeight * scale
    val pieceTopUnits: Float = top * scale
    val maxX0: Float = (SPACE_WIDTH - pieceWidthUnits).coerceAtLeast(0f)

    fun clampX0(x0: Float): Float = x0.coerceIn(0f, maxX0)

    /** Submitted solution: original bitmap pixels. */
    fun solution(x0: Float): Int = (clampX0(x0) / scale).roundToInt()

    /** Trail x: scene units. */
    fun trailX(x0: Float): Int = clampX0(x0).roundToInt()

    companion object {
        const val SPACE_WIDTH = 221f
    }
}

/** Slider captcha: drag the piece across the background until it sits
 *  exactly in the silhouette hole. */
@Composable
fun CaptchaView(
    challenge: CaptchaChallenge,
    strings: Strings,
    busy: Boolean,
    onSubmit: (solution: Int, trailX: List<Int>, trailY: List<Int>) -> Unit,
) {
    val background = remember(challenge) {
        BitmapFactory.decodeByteArray(challenge.background, 0, challenge.background.size)
    }
    val slider = remember(challenge) {
        BitmapFactory.decodeByteArray(challenge.slider, 0, challenge.slider.size)
    }
    val geometry = remember(challenge, background, slider) {
        if (background != null && slider != null) {
            CaptchaGeometry(
                background.width, background.height,
                slider.width, slider.height, challenge.top,
            )
        } else {
            null
        }
    }
    var widthPx by remember { mutableFloatStateOf(1f) }
    var x0 by remember(challenge) { mutableFloatStateOf(0f) }
    val trailX = remember(challenge) { mutableStateListOf<Int>() }
    val trailY = remember(challenge) { mutableStateListOf<Int>() }
    val density = LocalDensity.current
    val handlePx = with(density) { 48.dp.toPx() }
    val handleTravelPx = (widthPx - handlePx).coerceAtLeast(1f)
    val pxPerUnit = widthPx / CaptchaGeometry.SPACE_WIDTH

    fun recordTrail(touchYScene: Float) {
        val geo = geometry ?: return
        if (trailX.size < Validation.Captcha.MAX_TRAIL) {
            trailX += geo.trailX(x0)
            trailY += touchYScene.roundToInt().coerceIn(-50, 2000)
        }
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(strings.captchaHint, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(12.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (geometry != null && geometry.sceneHeight > 0f) {
                            Modifier.aspectRatio(CaptchaGeometry.SPACE_WIDTH / geometry.sceneHeight)
                        } else {
                            Modifier.height(180.dp)
                        },
                    )
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .onSizeChanged { widthPx = it.width.toFloat().coerceAtLeast(1f) }
                    .testTag("captcha_background")
                    .semantics { contentDescription = "captcha background" },
            ) {
                if (background != null) {
                    Image(
                        bitmap = background.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.FillBounds,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (slider != null && geometry != null) {
                    val pieceWidthDp = with(density) {
                        (geometry.pieceWidthUnits * pxPerUnit).toDp()
                    }
                    val pieceHeightDp = with(density) {
                        (geometry.pieceHeightUnits * pxPerUnit).toDp()
                    }
                    Image(
                        bitmap = slider.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.FillBounds,
                        modifier = Modifier
                            .offset {
                                IntOffset(
                                    (x0 * pxPerUnit).roundToInt(),
                                    (geometry.pieceTopUnits * pxPerUnit).roundToInt(),
                                )
                            }
                            .size(pieceWidthDp, pieceHeightDp)
                            .testTag("captcha_piece")
                            .semantics { contentDescription = "captcha piece" },
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .clip(RoundedCornerShape(28.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .testTag("captcha_slider_track")
                    .semantics { contentDescription = "captcha slider track" },
            ) {
                val handleOffsetPx = if (geometry != null && geometry.maxX0 > 0f) {
                    x0 / geometry.maxX0 * handleTravelPx
                } else {
                    0f
                }
                Box(
                    modifier = Modifier
                        .offset { IntOffset(handleOffsetPx.roundToInt(), 4.dp.roundToPx()) }
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                        .testTag("captcha_slider_handle")
                        .semantics { contentDescription = "captcha slider handle" }
                        .pointerInput(geometry, handleTravelPx) {
                            val geo = geometry ?: return@pointerInput
                            fun touchYScene(positionY: Float): Float {
                                // Map the touch y inside the 56dp track
                                // onto the captcha scene height.
                                val trackPx = 56.dp.toPx()
                                val yInTrack = (4.dp.toPx() + positionY)
                                    .coerceIn(0f, trackPx)
                                return yInTrack / trackPx * geo.sceneHeight
                            }
                            detectDragGestures(
                                onDragStart = { offset ->
                                    trailX.clear(); trailY.clear()
                                    recordTrail(touchYScene(offset.y))
                                },
                                onDragEnd = {
                                    recordTrail(geo.pieceTopUnits + geo.pieceHeightUnits / 2f)
                                },
                            ) { change, dragAmount ->
                                change.consume()
                                if (geo.maxX0 > 0f) {
                                    val dx0 = dragAmount.x / handleTravelPx * geo.maxX0
                                    x0 = geo.clampX0(x0 + dx0)
                                }
                                if (trailX.size < Validation.Captcha.MAX_TRAIL - 1) {
                                    recordTrail(touchYScene(change.position.y))
                                }
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowForward,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimary,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = {
                    val geo = geometry ?: return@Button
                    val solution = geo.solution(x0)
                    val xs = (trailX + geo.trailX(x0)).take(Validation.Captcha.MAX_TRAIL)
                    val ys = (
                        trailY + (geo.pieceTopUnits + geo.pieceHeightUnits / 2f).roundToInt()
                        ).take(xs.size)
                    if (Validation.Captcha.validateSolution(solution, xs, ys)) {
                        onSubmit(solution, xs, ys)
                    }
                },
                enabled = !busy && geometry != null,
                modifier = Modifier.fillMaxWidth().height(52.dp)
                    .testTag("captcha_submit")
                    .semantics { contentDescription = "captcha submit" },
            ) {
                Text(strings.captchaSubmit)
            }
        }
    }
}
