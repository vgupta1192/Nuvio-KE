package com.nuvio.tv.data.local

/**
 * The player OSD's button layout (Spec 173 D1; setting "Controls layout", D5-D7). [CENTRED]: Play
 * pinned on the screen centre, focus opens on it. [MINIMAL]: no on-screen Play or ±10 s (OK and
 * Left/Right do both), focus opens on the seek bar.
 */
enum class OsdControlsLayout { CENTRED, MINIMAL }
