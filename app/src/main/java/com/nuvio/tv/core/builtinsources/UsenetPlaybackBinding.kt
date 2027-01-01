package com.nuvio.tv.core.builtinsources

import com.nuvio.tv.core.builtinsources.usenet.UsenetSessions
import com.nuvio.tv.core.player.UsenetLiveStats
import com.nuvio.tv.core.player.UsenetPlayback
import com.nuvio.tv.core.player.UsenetSession
import com.nuvio.tv.core.profile.ProfileManager
import dagger.Binds
import dagger.Lazy
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Spec 163 U3c: the player's [UsenetPlayback], opening releases for the active profile. Every player gets one, so it builds
 * nothing (Z4): the sessions, their engine and client sit behind [Lazy] until the first open. [release] and [isLive] build
 * nothing either while no open ever ran.
 */
@Singleton
class UsenetPlaybackBinding @Inject constructor(
    private val sessions: Lazy<UsenetSessions>,
    private val profileManager: ProfileManager,
) : UsenetPlayback {
    /** Set on the first open: until then no session can exist, so nothing needs building. */
    @Volatile private var opened = false

    override suspend fun open(handle: String, season: Int?, episode: Int?): UsenetSession {
        opened = true
        return sessions.get().open(profileManager.activeProfileId.value, handle, season, episode)
    }

    override fun release(url: String) {
        if (opened) sessions.get().release(url)
    }

    override fun isLive(url: String): Boolean = opened && sessions.get().isLive(url)

    override suspend fun liveStats(url: String): UsenetLiveStats? = if (opened) sessions.get().liveStats(url) else null
}

@Module
@InstallIn(SingletonComponent::class)
abstract class UsenetPlaybackModule {
    @Binds
    abstract fun usenetPlayback(binding: UsenetPlaybackBinding): UsenetPlayback
}
