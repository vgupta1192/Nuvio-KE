package com.nuvio.tv.core.player

import android.content.Intent
import com.nuvio.tv.isFreshLaunchIntent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 164 P5 (A8 N2-6): a recreate, a restore or a Recents relaunch does not replay the launch extras. */
class PlayerStateRestoreTest {

    @Test
    fun `only a fresh launch acts on the Continue Watching extras`() {
        assertTrue(isFreshLaunchIntent(hasSavedInstanceState = false, intentFlags = 0))
        assertTrue(isFreshLaunchIntent(hasSavedInstanceState = false, intentFlags = Intent.FLAG_ACTIVITY_NEW_TASK))
        assertFalse(isFreshLaunchIntent(hasSavedInstanceState = true, intentFlags = 0))
        assertFalse(
            isFreshLaunchIntent(
                hasSavedInstanceState = false,
                intentFlags = Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY or Intent.FLAG_ACTIVITY_NEW_TASK
            )
        )
    }
}
