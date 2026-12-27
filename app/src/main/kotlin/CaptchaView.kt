package app.windbro

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** Slider captcha: drag the piece across the background. The solution and
 *  trail are reported in Windscribe's 221-unit coordinate space and
 *  bounds-checked again before submission (Validation.Captcha). */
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
    var widthPx by remember { mutableFloatStateOf(1f) }
    var dragPx by remember { mutableFloatStateOf(0f) }
    val trailX = remember { mutableStateListOf<Int>() }
    val trailY = remember { mutableStateListOf<Int>() }
    val density = LocalDensity.current

    fun toSpace(px: Float): Int =
        (px / widthPx * Validation.Captcha.SPACE_WIDTH).roundToInt()
            .coerceIn(0, Validation.Captcha.SPACE_WIDTH)

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(strings.captchaHint, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(12.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(180.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .onSizeChanged { widthPx = it.width.toFloat().coerceAtLeast(1f) }
                .testTag("captcha_background").semantics { contentDescription = "captcha background" },
        ) {
            if (background != null) {
                Image(
                    bitmap = background.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.FillBounds,
                    modifier = Modifier.fillMaxWidth().height(180.dp),
                )
            }
            if (slider != null) {
                val topDp = with(density) {
                    (challenge.top / 400f * 180.dp.toPx()).toDp()
                }
                Image(
                    bitmap = slider.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier
                        .offset { IntOffset(dragPx.roundToInt(), topDp.roundToPx()) }
                        .size(52.dp),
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
                .testTag("captcha_slider_track").semantics { contentDescription = "captcha slider track" },
        ) {
            Box(
                modifier = Modifier
                    .offset { IntOffset(dragPx.roundToInt(), 4.dp.roundToPx()) }
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
                    .testTag("captcha_slider_handle").semantics { contentDescription = "captcha slider handle" }
                    .pointerInput(widthPx) {
                        detectDragGestures(
                            onDragStart = {
                                trailX.clear(); trailY.clear()
                                trailX += toSpace(dragPx); trailY += challenge.top
                            },
                            onDragEnd = {
                                trailX += toSpace(dragPx); trailY += challenge.top
                            },
                        ) { change, dragAmount ->
                            change.consume()
                            val maxDrag = (widthPx - 56.dp.toPx()).coerceAtLeast(0f)
                            dragPx = (dragPx + dragAmount.x).coerceIn(0f, maxDrag)
                            if (trailX.size < Validation.Captcha.MAX_TRAIL - 1) {
                                trailX += toSpace(dragPx)
                                trailY += challenge.top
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
                val solution = toSpace(dragPx)
                val xs = (trailX + solution).take(Validation.Captcha.MAX_TRAIL)
                val ys = (trailY + challenge.top).take(xs.size)
                if (Validation.Captcha.validateSolution(solution, xs, ys)) {
                    onSubmit(solution, xs, ys)
                }
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().height(52.dp)
                .testTag("captcha_submit").semantics { contentDescription = "captcha submit" },
        ) {
            Text(strings.captchaSubmit)
        }
    }
    }
}
