package app.windbro

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Real flag images (flag-icons 7.5.0, MIT; pre-rendered PNGs, see
 *  tools/make_flags.py). UK maps to GB. Unknown codes get a code badge. */
@Composable
fun FlagImage(countryCode: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val code = when (countryCode.uppercase()) {
        "UK" -> "gb"
        else -> countryCode.lowercase()
    }
    val resId = remember(code) {
        if (code.length == 2) {
            context.resources.getIdentifier("flag_$code", "drawable", context.packageName)
        } else 0
    }
    Box(
        modifier = modifier
            .size(width = 44.dp, height = 33.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f), RoundedCornerShape(6.dp))
            .semantics { contentDescription = "flag $countryCode" },
        contentAlignment = Alignment.Center,
    ) {
        if (resId != 0) {
            Image(
                painter = painterResource(resId),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(width = 44.dp, height = 33.dp),
            )
        } else {
            Text(
                text = countryCode.uppercase().take(2).ifBlank { "?" },
                fontSize = 13.sp,
                fontWeight = FontWeight.ExtraBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
