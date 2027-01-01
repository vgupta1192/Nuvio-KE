package com.nuvio.tv.ui.components

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import com.nuvio.tv.R

/**
 * A bundled profile background (Spec 44 D3): a light-painted ribbon rendered by
 * `docs/design/generators/spec44/ribbons2.py` (own work, no licence), shipped as a 1920x1080 WebP.
 * [slug] (the generator's composition_palette) is stored in profile look entries: never rename or
 * reuse one. [nameRes] is the palette, as the approved mockup labels the tiles.
 */
@Immutable
data class BundledBackground(
    val slug: String,
    @param:StringRes val nameRes: Int,
    @param:DrawableRes val drawable: Int
)

/** The D3 round-3 set, in picker order (sandbox u44 v3 stage 6). */
object BundledBackgrounds {
    val all: List<BundledBackground> = listOf(
        BundledBackground("arch_ember", R.string.profile_background_arch_ember, R.drawable.background_arch_ember),
        BundledBackground("loop_magenta", R.string.profile_background_loop_magenta, R.drawable.background_loop_magenta),
        BundledBackground("sweep_teal", R.string.profile_background_sweep_teal, R.drawable.background_sweep_teal),
        BundledBackground("halo_gold", R.string.profile_background_halo_gold, R.drawable.background_halo_gold),
        BundledBackground("wave_cobalt", R.string.profile_background_wave_cobalt, R.drawable.background_wave_cobalt),
        BundledBackground("spiral_violet", R.string.profile_background_spiral_violet, R.drawable.background_spiral_violet),
        BundledBackground("cascade_emerald", R.string.profile_background_cascade_emerald, R.drawable.background_cascade_emerald),
        BundledBackground("infinity_ruby", R.string.profile_background_infinity_ruby, R.drawable.background_infinity_ruby)
    )

    val bySlug: Map<String, BundledBackground> = all.associateBy { it.slug }
}
