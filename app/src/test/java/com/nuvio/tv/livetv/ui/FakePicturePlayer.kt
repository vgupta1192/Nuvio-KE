package com.nuvio.tv.livetv.ui

import android.os.Looper
import android.view.View
import android.view.inspector.WindowInspector
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.ui.R as Media3R
import com.nuvio.tv.ui.ScreenHarness
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk

/** A player that only says its picture's size and first frame, for the real `PlayerView` on [screen]. [clear] it after the test. */
internal class FakePicturePlayer(private val screen: ScreenHarness) {

    private val listeners = mutableListOf<Player.Listener>()
    private var size = VideoSize.UNKNOWN

    val player = mockk<Player>(relaxed = true).also {
        every { it.applicationLooper } returns Looper.getMainLooper()
        every { it.isCommandAvailable(any()) } returns true
        every { it.playbackState } returns Player.STATE_READY
        every { it.currentTracks } returns Tracks.EMPTY
        every { it.currentCues } returns CueGroup.EMPTY_TIME_ZERO
        every { it.videoSize } answers { size }
        every { it.addListener(any()) } answers { listeners += firstArg<Player.Listener>() }
        every { it.removeListener(any()) } answers { listeners -= firstArg<Player.Listener>() }
    }

    fun sized(to: VideoSize) {
        size = to
        listeners.toList().forEach { it.onVideoSizeChanged(to) }
        screen.settle()
    }

    fun firstFrame() {
        listeners.toList().forEach { it.onRenderedFirstFrame() }
        screen.settle()
    }

    /** The view that is scaled. */
    val frame: View get() = WindowInspector.getGlobalWindowViews().firstNotNullOf { it.findViewById<View>(Media3R.id.exo_content_frame) }

    fun clear() = clearMocks(player)
}
