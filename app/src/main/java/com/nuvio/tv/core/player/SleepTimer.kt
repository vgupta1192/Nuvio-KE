package com.nuvio.tv.core.player

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/** What a screen that plays would leave behind if the sleep timer ran out now. */
sealed interface SleepPlay {
    /** Nothing plays and nothing would by itself. */
    data object Nothing : SleepPlay

    /** Paused, loading, or without an end (Live TV): the timer stops it, with the card first. */
    data object MustStop : SleepPlay

    /** Playing, and over by itself [ms] from now. */
    data class EndsIn(val ms: Long) : SleepPlay
}

/** The screen the sleep timer acts on: the player, or Live TV. Called on the main thread. */
interface SleepTarget {
    fun sleepPlay(): SleepPlay

    /** The warning card came up ([shown]) or went away with playback going on; not called when it ends in [sleepStop]. */
    fun onSleepCard(shown: Boolean) = Unit

    fun sleepStop()
}

sealed interface SleepTimerState {
    data object Off : SleepTimerState

    /** Runs out at [deadlineMs] on the timer's clock; [minutes] = the time picked. */
    data class At(val deadlineMs: Long, val minutes: Int) : SleepTimerState

    /** Stops where what [owner] plays ends, and nothing follows it. */
    data class EndOfTitle(val owner: SleepTarget) : SleepTimerState
}

/** The card counting down over [target]. */
data class SleepCard(val target: SleepTarget, val secondsLeft: Int)

/**
 * The sleep timer (Spec 222 X3-01): one for films, episodes and Live TV, in memory only. The screen that plays
 * [attach]es itself while it is started; with none, or with nothing to stop, a timer that runs out just ends.
 * The last minute shows [card], unless what plays is over within [PLAY_OUT_MS] after the timer: then it plays to its
 * end. A card always gets its full minute, so one that becomes due late moves the deadline. Main thread only.
 */
@Singleton
class SleepTimer internal constructor(private val scope: CoroutineScope, private val now: () -> Long) {

    @Inject
    constructor() : this(CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), SystemClock::elapsedRealtime)

    private val _state = MutableStateFlow<SleepTimerState>(SleepTimerState.Off)
    val state: StateFlow<SleepTimerState> = _state.asStateFlow()

    private val _card = MutableStateFlow<SleepCard?>(null)
    val card: StateFlow<SleepCard?> = _card.asStateFlow()

    private var target: SleepTarget? = null
    private var job: Job? = null

    fun setMinutes(minutes: Int) {
        set(SleepTimerState.At(now() + minutes * MINUTE_MS, minutes))
        job = scope.launch {
            while (true) delay(step() ?: break)
        }
    }

    fun setEndOfTitle(owner: SleepTarget) = set(SleepTimerState.EndOfTitle(owner))

    fun turnOff() = set(SleepTimerState.Off)

    private fun set(state: SleepTimerState) {
        job?.cancel()
        job = null
        _state.value = state
        hideCard()
    }

    fun attach(target: SleepTarget) {
        this.target = target
    }

    fun detach(target: SleepTarget) {
        if (this.target !== target) return
        this.target = null
        if (_card.value?.target === target) hideCard()
    }

    /** [owner] is left for good: "End of this episode" was its own. */
    fun leave(owner: SleepTarget) {
        detach(owner)
        if (waitsForEndOf(owner)) turnOff()
    }

    /** Whether nothing may start by itself after what [owner] plays now. */
    fun endsWithThisTitle(owner: SleepTarget): Boolean = when (val state = _state.value) {
        SleepTimerState.Off -> false
        is SleepTimerState.EndOfTitle -> state.owner === owner
        is SleepTimerState.At -> target === owner && state.deadlineMs - now() <= WARN_MS
    }

    /** Whether only the end of what [owner] plays is left to wait for: so chosen, or a time that ran out and lets it play out. */
    fun waitsForEndOf(owner: SleepTarget): Boolean = (_state.value as? SleepTimerState.EndOfTitle)?.owner === owner

    /** When a running time is up on the wall clock, which reads [wallNowMs] now; null without one. */
    fun stopsAtMs(wallNowMs: Long): Long? =
        (_state.value as? SleepTimerState.At)?.let { wallNowMs + it.deadlineMs - now() }

    /** Acts on where the timer stands; returns how long to wait before the next look, null once it is over. */
    private fun step(): Long? {
        val at = _state.value as? SleepTimerState.At ?: return null
        val left = at.deadlineMs - now()
        if (left > WARN_MS) {
            hideCard()
            // Not one long wait: it stands still while the TV sleeps, the deadline does not.
            return (left - WARN_MS).coerceAtMost(RECHECK_MS)
        }
        val on = target
        val play = on?.sleepPlay() ?: SleepPlay.Nothing
        val toNextSecond = (left - 1).mod(SECOND_MS) + 1
        if (left < -LATE_MS || on == null || play == SleepPlay.Nothing) {
            hideCard()
            if (left > 0) return toNextSecond
            _state.value = SleepTimerState.Off
            return null
        }
        if (play is SleepPlay.EndsIn && play.ms <= left + PLAY_OUT_MS) {
            hideCard()
            if (left > 0) return toNextSecond
            _state.value = SleepTimerState.EndOfTitle(on)
            return null
        }
        if (_card.value?.target !== on) {
            hideCard()
            _state.value = at.copy(deadlineMs = now() + WARN_MS)
            _card.value = SleepCard(on, (WARN_MS / SECOND_MS).toInt())
            on.onSleepCard(true)
            return SECOND_MS
        }
        if (left <= 0) {
            _card.value = null
            _state.value = SleepTimerState.Off
            on.sleepStop()
            return null
        }
        _card.value = SleepCard(on, ((left + SECOND_MS - 1) / SECOND_MS).toInt())
        return toNextSecond
    }

    private fun hideCard() {
        val shown = _card.value ?: return
        _card.value = null
        shown.target.onSleepCard(false)
    }

    companion object {
        /** The times offered, and what the card's first button gives. */
        val MINUTES = listOf(15, 30, 60, 90)
        const val MORE_MINUTES = 15

        internal const val WARN_MS = 60_000L
        internal const val PLAY_OUT_MS = 10 * 60_000L

        /** Further past its deadline than this, the TV slept through it. */
        internal const val LATE_MS = 5_000L
        internal const val RECHECK_MS = 30_000L
        private const val MINUTE_MS = 60_000L
        private const val SECOND_MS = 1_000L
    }
}
