package com.nuvio.tv.ui.screens.cast

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.nuvio.tv.R
import java.util.Locale

/**
 * TMDB's credit departments (its `/configuration/jobs` list, plus "Creator"), which TMDB sends in English whatever
 * the request language. The name stays the data (tab keys, matching: `ACTING_DEPARTMENT`); this is only its label
 * (Spec 192 T1c.4). Null for a name TMDB may add later: shown as sent.
 */
@StringRes
internal fun tmdbDepartmentRes(name: String): Int? = when (name.trim().lowercase(Locale.ROOT)) {
    "acting" -> R.string.tmdb_department_acting
    "art" -> R.string.tmdb_department_art
    "camera" -> R.string.tmdb_department_camera
    "costume & make-up" -> R.string.tmdb_department_costume_makeup
    "creator" -> R.string.tmdb_department_creator
    "crew" -> R.string.tmdb_department_crew
    "directing" -> R.string.tmdb_department_directing
    "editing" -> R.string.tmdb_department_editing
    "lighting" -> R.string.tmdb_department_lighting
    "production" -> R.string.tmdb_department_production
    "sound" -> R.string.tmdb_department_sound
    "visual effects" -> R.string.tmdb_department_visual_effects
    "writing" -> R.string.tmdb_department_writing
    else -> null
}

/** [name]'s label in composition. */
@Composable
internal fun tmdbDepartmentLabel(name: String): String = tmdbDepartmentRes(name)?.let { stringResource(it) } ?: name
