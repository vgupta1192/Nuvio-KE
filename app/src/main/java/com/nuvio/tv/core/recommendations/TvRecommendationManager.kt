package com.nuvio.tv.core.recommendations

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import androidx.tvprovider.media.tv.TvContractCompat
import com.nuvio.tv.core.artwork.ArtworkPickRepository
import com.nuvio.tv.core.artwork.ArtworkPickState
import com.nuvio.tv.core.artwork.ArtworkPicks
import com.nuvio.tv.core.artwork.addressForOtherApps
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.artworkTitleKeys
import com.nuvio.tv.domain.model.ContinueWatchingItem
import com.nuvio.tv.domain.model.NextUpInfo
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.hasPlayableStreamTarget
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/** Spec 160 D8: most launcher entries a rebuild writes. */
internal const val WATCH_NEXT_MAX_ENTRIES = 10

/** Quiet time after Home's list (re)appears before the rebuild runs, so partial passes settle. */
internal const val WATCH_NEXT_SETTLE_MS = 3_000L

/** How long a write waits for a profile's picks (Spec 224), within the 5 s Android gives a row after leaving the app. */
internal const val PICKS_WAIT_MS = 1_000L

@Singleton
class TvRecommendationManager internal constructor(
    private val context: Context,
    private val programBuilder: ProgramBuilder,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val picksFor: (profileId: Int) -> Flow<ArtworkPicks>
) {

    @Inject constructor(
        @ApplicationContext context: Context,
        programBuilder: ProgramBuilder,
        artworkPicks: ArtworkPickRepository
    ) : this(context, programBuilder, CoroutineScope(SupervisorJob() + Dispatchers.IO), Dispatchers.IO, artworkPicks::picksFor)

    // Serialises Watch Next writes (no interleaving of one write's provider calls with
    // another's) but does not order them: an upsert can still land after a removal that
    // was issued later. The player heals that by re-pruning on later completed saves.
    private val mutex = Mutex()
    private val syncedFingerprints = ConcurrentHashMap<String, ProgramFingerprint>()

    /**
     * Spec 160 D2: the launcher row is rebuilt from the active profile's Continue watching as Home
     * publishes it (cap and content filters already applied). [writeSeq] orders publishes against
     * the player's direct writes: a title written directly after the snapshot was taken is left to
     * the player, and an episode or title removed after it is not written back, so a rebuild right
     * after a play or removal (pressing Home) does not undo it.
     * Residual: a publish computed before a write but landing after it is trusted; the next
     * publish and rebuild correct it. D9: titles the gates still hide pending a lookup are left
     * out (never a blocked title shown); the next rebuild adds them.
     */
    private class Snapshot(val targets: List<WatchNextTarget>, val seq: Long, val profileId: Int?)

    private class DirectWrite(val rowId: String, val seq: Long)

    private val writeSeq = AtomicLong()
    // snapshot, pending, rebuildOwed and settleJob change together under settleLock: a reset racing
    // the settle job's end must not be lost. It guards directWrites and removals too.
    private val settleLock = Any()
    // The player's last write per title.
    private val directWrites = HashMap<String, DirectWrite>()
    // An episode's removal keeps only that episode out, so the title's next one can be written (Spec 228 F45).
    private val removals = HashMap<WatchNextRemoval, Long>()
    // What a rebuild writes. Null while owed: a list being replaced is never written.
    @Volatile private var snapshot: Snapshot? = null
    // While owed, the latest list; it becomes [snapshot] once quiet for WATCH_NEXT_SETTLE_MS.
    private var pending: Snapshot? = null
    // Owed at start and after every reset (profile switch): the first settled list rebuilds.
    private var rebuildOwed = true
    private var settleJob: Job? = null
    // Spec 224: whose picks a direct write shows. Null until a player opens under a known profile.
    @Volatile private var playbackProfileId: Int? = null
    // Main thread only (activity callbacks).
    private val startedActivities = HashSet<Activity>()

    private data class ProgramFingerprint(
        val title: String?,
        val position: Long,
        val duration: Long,
        val poster: String?,
        val backdrop: String?,
        val pickedArt: String?,
        val season: Int?,
        val episode: Int?
    )

    companion object {
        const val TAG = "TvRecommendation"
    }

    init {
        (context as? Application)?.registerActivityLifecycleCallbacks(BackgroundWatcher())
    }

    /** A player opened under [profileId] (null = not known): its saves show that profile's picked pictures. */
    fun onPlayerOpened(profileId: Int?) {
        playbackProfileId = profileId
    }

    /**
     * The picks of [profileId] now (Spec 224), for one write; null = none may be shown: no known profile, or its picks are
     * not read in time. A profile under a limit answers with none. Asked at every write, so a changed pick or limit needs
     * no signal of its own: it changes in the app, and leaving the app rebuilds the row.
     */
    private suspend fun readPicks(profileId: Int?): ArtworkPicks? {
        if (profileId == null) return null
        return withTimeoutOrNull(PICKS_WAIT_MS) {
            picksFor(profileId).first { it.state != ArtworkPickState.NotRead && it.state != ArtworkPickState.Waiting }
        }
    }

    suspend fun updateSingleWatchNextProgram(progress: WatchProgress) {
        if (!isTvDevice()) return
        val id = watchNextId(progress.contentId, progress.season, progress.episode)
        synchronized(settleLock) {
            directWrites[progress.contentId] = DirectWrite(id, writeSeq.incrementAndGet())
        }
        mutex.withLock {
            withContext(io) {
                try {
                    val pickedArt = readPicks(playbackProfileId)?.watchNextArt(progress)
                    val newFingerprint = ProgramFingerprint(
                        title = progress.name,
                        position = progress.position,
                        duration = progress.duration,
                        poster = progress.poster,
                        backdrop = progress.backdrop,
                        pickedArt = pickedArt,
                        season = progress.season,
                        episode = progress.episode
                    )
                    val oldFingerprint = syncedFingerprints[id]
                    if (oldFingerprint != null &&
                        oldFingerprint.title == newFingerprint.title &&
                        oldFingerprint.poster == newFingerprint.poster &&
                        oldFingerprint.backdrop == newFingerprint.backdrop &&
                        oldFingerprint.pickedArt == newFingerprint.pickedArt &&
                        oldFingerprint.season == newFingerprint.season &&
                        oldFingerprint.episode == newFingerprint.episode &&
                        oldFingerprint.duration == newFingerprint.duration &&
                        abs(oldFingerprint.position - newFingerprint.position) < 2_000L
                    ) {
                        return@withContext
                    }

                    // Ids are per episode: drop the title's other rows (e.g. the previous
                    // episode) so the launcher shows one entry per title.
                    dropRows { it != id && watchNextIdMatchesContentId(it, progress.contentId) }

                    val program = programBuilder.buildWatchNextProgram(progress, pickedArt = pickedArt)
                    programBuilder.upsertWatchNextProgram(program, id, restoreRemoved = true)
                    syncedFingerprints[id] = newFingerprint
                } catch (e: Exception) {
                    Log.w(TAG, "updateSingleWatchNextProgram failed", e)
                }
            }
        }
    }

    suspend fun onProgressRemoved(contentId: String, season: Int? = null, episode: Int? = null) =
        onProgressRemoved(listOf(WatchNextRemoval(contentId, season, episode)))

    /**
     * Drops the launcher rows of removed or finished items: per item with season and episode,
     * that episode's row and the title's bare row only; otherwise every row of the title.
     * One provider scan for the whole batch. Provider failures are logged inside
     * [ProgramBuilder]; callers guard their own boundary.
     */
    suspend fun onProgressRemoved(removed: Collection<WatchNextRemoval>) {
        if (removed.isEmpty() || !isTvDevice()) return
        synchronized(settleLock) {
            val seq = writeSeq.incrementAndGet()
            removed.forEach { removals[it] = seq }
            // The row the player wrote is gone: there is nothing of the player's left to keep.
            directWrites.values.removeIf { removed.matchesRow(it.rowId) }
        }
        mutex.withLock {
            withContext(io) {
                dropRows { removed.matchesRow(it) }
            }
        }
    }

    /**
     * Home's resolved Continue watching. Kept for the next background rebuild. After a start or a
     * reset it is held as pending and becomes the rebuild source, and is written, only once no newer
     * list has come for [WATCH_NEXT_SETTLE_MS]: an interim (emptied, partly refilled) list is never
     * written. [profileId] is the profile the list is of, null = not known: the row shows its picked pictures (Spec 224).
     */
    fun publishContinueWatching(items: List<ContinueWatchingItem>, profileId: Int?) {
        if (!isTvDevice()) return
        val targets = watchNextTargets(items)
        synchronized(settleLock) {
            val seq = writeSeq.incrementAndGet()
            val next = Snapshot(targets, seq, profileId)
            directWrites.values.removeIf { it.seq < seq }
            removals.values.removeIf { it < seq }
            if (!rebuildOwed) {
                snapshot = next
                return
            }
            pending = next
            settleJob?.cancel()
            settleJob = scope.launch {
                delay(WATCH_NEXT_SETTLE_MS)
                synchronized(settleLock) {
                    // A reset cancelled this job: its owed rebuild waits for the next list.
                    if (!isActive) return@launch
                    snapshot = pending
                    pending = null
                    rebuildOwed = false
                }
                rebuild()
            }
        }
    }

    /**
     * Home's list is being replaced (profile switch, cache clear, sort or next-up setting change):
     * nothing is written until the new list settles.
     */
    fun onContinueWatchingReset() {
        synchronized(settleLock) {
            snapshot = null
            pending = null
            rebuildOwed = true
            settleJob?.cancel()
        }
    }

    /**
     * The app left the foreground: publish the latest list now (Watch Next guideline: within 5 s).
     * While a list is still settling, its settle job writes it instead.
     */
    internal fun onAppBackgrounded() {
        if (!isTvDevice() || snapshot == null) return
        scope.launch { rebuild() }
    }

    /** Makes the provider rows match the snapshot, writing only rows that changed. */
    internal suspend fun rebuild() {
        mutex.withLock {
            val profileId = (snapshot ?: return@withLock).profileId
            val picks = readPicks(profileId)
            // Read under the lock, after the picks: a publish or reset made while waiting is the one that counts. The
            // later writes and removals are taken with it, before a later publish can prune them.
            val (targets, protectedIds) = synchronized(settleLock) {
                // Another profile's list came through a reset, whose own rebuild follows.
                val current = snapshot?.takeIf { it.profileId == profileId } ?: return@withLock
                val removed = removals.filterValues { it > current.seq }.keys
                current.targets.filterNot { (p) -> removed.matchesRow(watchNextId(p.contentId, p.season, p.episode)) } to
                    directWrites.filterValues { it.seq > current.seq }.keys.toSet()
            }
            withContext(io) {
                try {
                    val existing = programBuilder.readWatchNextRows() ?: return@withContext
                    val plan = planWatchNextRebuild(
                        targets.map { it.copy(pickedArt = picks?.watchNextArt(it.progress)) }, existing, protectedIds
                    )
                    if (plan.deleteIds.isNotEmpty()) dropRows { it in plan.deleteIds }
                    plan.upserts.forEach { (progress, watchNextType, pickedArt) ->
                        val id = watchNextId(progress.contentId, progress.season, progress.episode)
                        programBuilder.upsertWatchNextProgram(
                            programBuilder.buildWatchNextProgram(progress, watchNextType, pickedArt),
                            id,
                            restoreRemoved = false
                        )
                        // The per-play skip must not hide a later save behind the snapshot's values.
                        syncedFingerprints.remove(id)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "rebuild failed", e)
                }
            }
        }
    }

    /**
     * Backgrounded = the last started activity stopped. A set, not a count, so an activity started
     * before this singleton registered cannot drive it below zero.
     */
    private inner class BackgroundWatcher : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) {
            startedActivities.add(activity)
        }

        override fun onActivityStopped(activity: Activity) {
            startedActivities.remove(activity)
            if (startedActivities.isEmpty() && !activity.isChangingConfigurations) onAppBackgrounded()
        }

        override fun onActivityDestroyed(activity: Activity) {
            startedActivities.remove(activity)
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    }

    /** Provider rows and their fingerprints go by one predicate, so the two cannot drift. */
    private fun dropRows(matches: (String) -> Boolean) {
        programBuilder.removeWatchNextRows(matches)
        syncedFingerprints.keys.removeAll(matches)
    }

    private fun isTvDevice(): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
}

/** One launcher entry a rebuild writes: what it shows, its Watch Next type and the viewer's picked picture, if any. */
internal data class WatchNextTarget(
    val progress: WatchProgress,
    val watchNextType: Int = TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE,
    val pickedArt: String? = null
)

/** Picked as on Home's landscape cards (Spec 211 D10): the landscape pick, then the backdrop pick; null = the title's own. */
private fun ArtworkPicks.watchNextArt(progress: WatchProgress): String? = addressForOtherApps(
    artworkTitleKeys(progress.contentType, progress.contentId),
    listOf(ArtworkType.LANDSCAPE, ArtworkType.BACKDROP)
)

/**
 * The entries a rebuild writes from Home's Continue watching: in-progress titles (CONTINUE) and aired
 * next-up episodes (D3/D6: NEW for a release alert, which covers a new season, else NEXT; never an
 * unaired one). Most recent first whatever the row's sort mode (D8; a next-up counts by Home's
 * sortTimestamp, the release time for an alert), one per title, capped.
 */
internal fun watchNextTargets(items: List<ContinueWatchingItem>): List<WatchNextTarget> =
    items.asSequence()
        .mapNotNull { item ->
            when (item) {
                is ContinueWatchingItem.InProgress -> WatchNextTarget(item.progress)
                is ContinueWatchingItem.NextUp -> item.info.takeIf { it.hasAired && it.hasPlayableStreamTarget() }?.let { info ->
                    WatchNextTarget(
                        info.toWatchNextProgress(),
                        if (info.isReleaseAlert) TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEW
                        else TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT
                    )
                }
            }
        }
        .sortedByDescending { it.progress.lastWatched }
        .distinctBy { it.progress.contentId }
        .take(WATCH_NEXT_MAX_ENTRIES)
        .toList()

/**
 * A next-up episode as the builder's input (D7): the show's art (backdrop, poster fallback in the
 * builder), never the episode still (spoilers); no position, so no progress bar; the episode's
 * videoId, so a tap opens that episode's stream list as Home's next-up card does.
 */
private fun NextUpInfo.toWatchNextProgress() = WatchProgress(
    contentId = contentId,
    contentType = contentType,
    name = name,
    poster = poster,
    backdrop = backdrop,
    logo = logo,
    videoId = videoId,
    season = season,
    episode = episode,
    episodeTitle = episodeTitle,
    position = 0L,
    duration = 0L,
    lastWatched = sortTimestamp
)

internal data class WatchNextRebuildPlan(val deleteIds: Set<String>, val upserts: List<WatchNextTarget>)

/**
 * Rows to delete (not a target) and targets to write (absent, or fingerprint changed). Titles in
 * [protectedContentIds] were written directly after the snapshot and are left as they are. A row
 * the user removed from the launcher (not browsable) is never deleted or rewritten: deleting it
 * would let a later insert bring it back.
 */
internal fun planWatchNextRebuild(
    targets: List<WatchNextTarget>,
    existing: Map<String, WatchNextRowState>,
    protectedContentIds: Set<String>
): WatchNextRebuildPlan {
    val targetIds = targets.mapTo(HashSet()) { (p) -> watchNextId(p.contentId, p.season, p.episode) }
    val deleteIds = existing.filterTo(HashMap()) { (id, row) ->
        row.browsable && id !in targetIds && protectedContentIds.none { watchNextIdMatchesContentId(id, it) }
    }.keys
    val upserts = targets.filter { (p, watchNextType, pickedArt) ->
        val row = existing[watchNextId(p.contentId, p.season, p.episode)]
        p.contentId !in protectedContentIds &&
            row?.browsable != false &&
            row?.fingerprint != watchNextFingerprint(p, watchNextType, pickedArt)
    }
    return WatchNextRebuildPlan(deleteIds, upserts)
}

/** One launcher-row removal; season and episode both set = episode scope, else whole title. */
data class WatchNextRemoval(val contentId: String, val season: Int? = null, val episode: Int? = null)

private fun Collection<WatchNextRemoval>.matchesRow(rowId: String): Boolean =
    any { watchNextIdMatchesRemoval(rowId, it.contentId, it.season, it.episode) }
