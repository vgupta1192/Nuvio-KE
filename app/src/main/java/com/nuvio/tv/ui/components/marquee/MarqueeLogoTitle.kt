package com.nuvio.tv.ui.components.marquee

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.request.transformations
import com.nuvio.tv.ui.artwork.pictureOr
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.theme.forContent
import com.nuvio.tv.ui.util.TrimAlphaTransformation

/**
 * A title over artwork: the [logo] (fit, start-aligned, in a [logoHeight] x ≤[logoMaxWidth] box
 * and decoded at that box) when it loads, else [title] in [textStyle] on up to two lines.
 * [pickedLogo] is the viewer's picked logo (Spec 211): drawn instead, [logo] following if it fails.
 */
@Composable
internal fun MarqueeLogoTitle(
    title: String,
    logo: String?,
    logoHeight: Dp,
    logoMaxWidth: Dp,
    textStyle: TextStyle,
    modifier: Modifier = Modifier,
    pickedLogo: String? = null
) {
    var logoFailed by remember(logo, pickedLogo) { mutableStateOf(false) }
    val ownLogo = logo?.takeIf { it.isNotBlank() }
    val logoUrl = (pickedLogo ?: ownLogo)?.takeUnless { logoFailed }
    if (logoUrl != null) {
        MarqueeLogoImage(
            logoUrl = logoUrl,
            picked = pickedLogo != null,
            fallbackUrl = ownLogo,
            contentDescription = title,
            logoHeight = logoHeight,
            logoMaxWidth = logoMaxWidth,
            onError = { logoFailed = true },
            modifier = modifier
        )
    } else {
        Text(
            text = title,
            style = textStyle.forContent(),
            color = NuvioTheme.colors.TextPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier
        )
    }
}

/**
 * The logo image of [MarqueeLogoTitle], decoded at the [logoMaxWidth] x [logoHeight] box. By
 * default it fills that box (fit, start-aligned); [hug] sizes it to the fitted image instead, so a
 * wide logo leaves no empty band under it (Spec 173, the OSD title). [trimAlpha] crops transparent
 * margins and faint baked shadows via [TrimAlphaTransformation] so the logo aligns flush with
 * adjacent text and fills its height box. The caller owns the fallback: [onError] reports a load
 * failure. [picked]: [logoUrl] is a picked logo (Spec 211), and [fallbackUrl], when there is one, is tried before
 * [onError].
 */
@Composable
internal fun MarqueeLogoImage(
    logoUrl: String,
    contentDescription: String,
    logoHeight: Dp,
    logoMaxWidth: Dp,
    onError: () -> Unit,
    modifier: Modifier = Modifier,
    hug: Boolean = false,
    trimAlpha: Boolean = false,
    picked: Boolean = false,
    fallbackUrl: String? = null
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val logoModel = remember(context, logoUrl, picked, fallbackUrl, density, logoHeight, logoMaxWidth, trimAlpha) {
        with(density) {
            ImageRequest.Builder(context)
                .apply { if (picked) pictureOr(fallbackUrl, logoUrl) else data(logoUrl) }
                .crossfade(true)
                .size(logoMaxWidth.roundToPx(), logoHeight.roundToPx())
                .apply { if (trimAlpha) transformations(TrimAlphaTransformation()) }
                .build()
        }
    }
    AsyncImage(
        model = logoModel,
        contentDescription = contentDescription,
        onError = { onError() },
        modifier = if (hug) {
            modifier
                .heightIn(max = logoHeight)
                .widthIn(max = logoMaxWidth)
        } else {
            modifier
                .height(logoHeight)
                .widthIn(max = logoMaxWidth)
                .fillMaxWidth()
        },
        contentScale = ContentScale.Fit,
        alignment = Alignment.CenterStart
    )
}
