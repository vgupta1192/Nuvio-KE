package com.nuvio.tv.core.auth

import android.content.Context
import com.nuvio.tv.core.recommendations.WatchNextRowMemory
import com.nuvio.tv.data.local.PhoneSubtitleStore
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AccountLocalDataResetServiceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `sign-out deletes every subtitle file sent from a phone and the launcher row memory, and leaves the TV's own files`() = runTest {
        val sent = File(tmp.root, "${PhoneSubtitleStore.FOLDER}/p2-x-1-a.srt").apply { parentFile!!.mkdirs(); writeText("x") }
        val rowMemory = File(tmp.root, WatchNextRowMemory.FILE_NAME).apply { writeText("[]") }
        val fonts = File(tmp.root, "user-subtitle-fonts/a.ttf").apply { parentFile!!.mkdirs(); writeText("x") }
        val context = mockk<Context> { every { filesDir } returns tmp.root }
        AccountLocalDataResetService(
            context, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true)
        ).clearAfterSignOut()
        assertFalse(sent.parentFile!!.exists())
        assertFalse(rowMemory.exists())
        assertTrue(fonts.exists())
    }
}
