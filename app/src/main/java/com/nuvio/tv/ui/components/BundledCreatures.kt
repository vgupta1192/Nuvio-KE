package com.nuvio.tv.ui.components

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.LocalLookSets

/**
 * A bundled avatar (Spec 44 D1): a Microsoft Fluent Emoji 3D head (MIT, licence text in
 * `assets/licenses/fluentui-emoji-LICENSE.txt`), a transparent 256 px WebP drawn on a disc in
 * [colorHex]. [slug] is stored in profile look entries: never rename or reuse one. [nameRes] is the
 * name the picker shows.
 */
@Immutable
data class BundledCreature(
    val slug: String,
    @param:StringRes val nameRes: Int,
    @param:DrawableRes val drawable: Int,
    val colorHex: String
)

/** The Creatures category (D1), in picker order; the first 22 colours are the approved mockup's. */
object BundledCreatures {
    val all: List<BundledCreature> = listOf(
        BundledCreature("fox", R.string.avatar_creature_fox, R.drawable.creature_fox, "#E8743B"),
        BundledCreature("panda", R.string.avatar_creature_panda, R.drawable.creature_panda, "#5B6B7A"),
        BundledCreature("koala", R.string.avatar_creature_koala, R.drawable.creature_koala, "#6F8FA6"),
        BundledCreature("tiger_face", R.string.avatar_creature_tiger_face, R.drawable.creature_tiger_face, "#D9822B"),
        BundledCreature("lion", R.string.avatar_creature_lion, R.drawable.creature_lion, "#C99A2E"),
        BundledCreature("frog", R.string.avatar_creature_frog, R.drawable.creature_frog, "#4C9A4A"),
        BundledCreature("owl", R.string.avatar_creature_owl, R.drawable.creature_owl, "#8D6E63"),
        BundledCreature("penguin", R.string.avatar_creature_penguin, R.drawable.creature_penguin, "#3F5B8A"),
        BundledCreature("unicorn", R.string.avatar_creature_unicorn, R.drawable.creature_unicorn, "#9C6ADE"),
        BundledCreature("dog_face", R.string.avatar_creature_dog_face, R.drawable.creature_dog_face, "#B07A4F"),
        BundledCreature("cat_face", R.string.avatar_creature_cat_face, R.drawable.creature_cat_face, "#E0A030"),
        BundledCreature("monkey_face", R.string.avatar_creature_monkey_face, R.drawable.creature_monkey_face, "#9A6B4B"),
        BundledCreature("rabbit_face", R.string.avatar_creature_rabbit_face, R.drawable.creature_rabbit_face, "#C57BA0"),
        BundledCreature("hamster", R.string.avatar_creature_hamster, R.drawable.creature_hamster, "#D08A5C"),
        BundledCreature("dragon_face", R.string.avatar_creature_dragon_face, R.drawable.creature_dragon_face, "#2E9E83"),
        BundledCreature("octopus", R.string.avatar_creature_octopus, R.drawable.creature_octopus, "#D2557A"),
        BundledCreature("mouse_face", R.string.avatar_creature_mouse_face, R.drawable.creature_mouse_face, "#8A8FA8"),
        BundledCreature("wolf", R.string.avatar_creature_wolf, R.drawable.creature_wolf, "#607080"),
        BundledCreature("hatching_chick", R.string.avatar_creature_hatching_chick, R.drawable.creature_hatching_chick, "#D9B33A"),
        BundledCreature("pig_face", R.string.avatar_creature_pig_face, R.drawable.creature_pig_face, "#D9708A"),
        BundledCreature("bear", R.string.avatar_creature_bear, R.drawable.creature_bear, "#8B5A3C"),
        BundledCreature("cow_face", R.string.avatar_creature_cow_face, R.drawable.creature_cow_face, "#7A8A6A"),
        BundledCreature("horse_face", R.string.avatar_creature_horse_face, R.drawable.creature_horse_face, "#8B5E3C"),
        BundledCreature("boar", R.string.avatar_creature_boar, R.drawable.creature_boar, "#8D5A4A"),
        BundledCreature("polar_bear", R.string.avatar_creature_polar_bear, R.drawable.creature_polar_bear, "#7A9CB8"),
        BundledCreature("raccoon", R.string.avatar_creature_raccoon, R.drawable.creature_raccoon, "#6B7280"),
        BundledCreature("parrot", R.string.avatar_creature_parrot, R.drawable.creature_parrot, "#CB4D55"),
        BundledCreature("flamingo", R.string.avatar_creature_flamingo, R.drawable.creature_flamingo, "#D14780"),
        BundledCreature("turtle", R.string.avatar_creature_turtle, R.drawable.creature_turtle, "#4C9A6A"),
        BundledCreature("spouting_whale", R.string.avatar_creature_spouting_whale, R.drawable.creature_spouting_whale, "#4791D1"),
        BundledCreature("dolphin", R.string.avatar_creature_dolphin, R.drawable.creature_dolphin, "#47A0D1"),
        BundledCreature("robot", R.string.avatar_creature_robot, R.drawable.creature_robot, "#5C7FA3"),
        BundledCreature("alien", R.string.avatar_creature_alien, R.drawable.creature_alien, "#6CBD5A"),
        BundledCreature("ghost", R.string.avatar_creature_ghost, R.drawable.creature_ghost, "#8A7FC0"),
        BundledCreature("alien_monster", R.string.avatar_creature_alien_monster, R.drawable.creature_alien_monster, "#6D56A1"),
        BundledCreature("t_rex", R.string.avatar_creature_t_rex, R.drawable.creature_t_rex, "#43A87A"),
        BundledCreature("baby_chick", R.string.avatar_creature_baby_chick, R.drawable.creature_baby_chick, "#D19D47"),
        BundledCreature("orangutan", R.string.avatar_creature_orangutan, R.drawable.creature_orangutan, "#D07045"),
        BundledCreature("peacock", R.string.avatar_creature_peacock, R.drawable.creature_peacock, "#3E9C8F"),
        BundledCreature("butterfly", R.string.avatar_creature_butterfly, R.drawable.creature_butterfly, "#AC4A55")
    )

    val bySlug: Map<String, BundledCreature> = all.associateBy { it.slug }
}

/** The bundled sets local looks resolve against; [LocalLookLibrary] adds the current My photos. */
val BundledLookSets = LocalLookSets(
    photoIds = emptySet(),
    bundledAvatars = BundledCreatures.bySlug.keys,
    bundledBackgrounds = BundledBackgrounds.bySlug.keys
)
