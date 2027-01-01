package com.nuvio.tv.livetv.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavHostController
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.livetv.data.ChannelRepository
import com.nuvio.tv.livetv.data.HiddenChannelStore
import com.nuvio.tv.livetv.data.LiveReminder
import com.nuvio.tv.livetv.data.LiveReminderId
import com.nuvio.tv.livetv.data.LiveTvUserStore
import com.nuvio.tv.livetv.data.ProfileLiveChannelsStore
import com.nuvio.tv.livetv.model.Channel
import com.nuvio.tv.livetv.source.SourceStore
import com.nuvio.tv.navigateToTopBarRoute
import com.nuvio.tv.ui.components.marquee.FACT_SEPARATOR
import com.nuvio.tv.ui.components.marquee.MarqueeEyebrow
import com.nuvio.tv.ui.components.marquee.MarqueeGlassTextButton
import com.nuvio.tv.ui.components.marquee.MarqueeVeilDialog
import com.nuvio.tv.ui.navigation.Screen
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.theme.forContent
import com.nuvio.tv.ui.util.bidiIsolate
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Date
import javax.inject.Inject
import javax.inject.Singleton

// Live TV reminders (Spec 225 D4; sandbox spec-220-live-tv-features v1 stages D2, D3): the card when a programme starts.

/** What the reminder card and Live TV tell each other: the channel Watch asks for, and the one already playing. */
@Singleton
class LiveReminderLink @Inject constructor() {

    data class Ask(val profileId: Int, val key: String)

    private val _asked = MutableStateFlow<Ask?>(null)

    /** The channel Live TV is to open, until it [take]s it. */
    val asked: StateFlow<Ask?> = _asked.asStateFlow()

    fun ask(ask: Ask) {
        _asked.value = ask
    }

    fun take(): Ask? = _asked.getAndUpdate { null }

    private var player: Any? = null

    /** The channel Live TV tunes or plays; null when none. */
    var playing: String? = null
        private set

    /** [owner]'s player tunes or plays channel [key]; its null leaves another owner's channel. Main thread. */
    fun setPlaying(owner: Any, key: String?) {
        if (key == null && player !== owner) return
        player = owner
        playing = key
    }
}

/** The card showing: [channel] as Live TV holds it when it is loaded (its logo), else what the reminder kept. */
data class LiveReminderCard(val profileId: Int, val reminder: LiveReminder, val channel: Channel)

/**
 * Shows each reminder of the active profile as its programme starts, while [run] runs. No card for a channel the
 * profile may not see at that moment, one hidden, one whose source is gone, one already playing, or when any of
 * that cannot be read; a card not shown is not made up for. Two at once show one after the other.
 */
@HiltViewModel
class LiveReminderViewModel internal constructor(
    private val profileId: Flow<Int?>,
    private val userStore: LiveTvUserStore,
    private val channelsStore: ProfileLiveChannelsStore,
    private val hidden: HiddenChannelStore,
    private val sources: SourceStore,
    private val channels: ChannelRepository,
    private val link: LiveReminderLink,
    private val nowMs: () -> Long
) : ViewModel() {

    @Inject
    constructor(
        profileManager: ProfileManager,
        userStore: LiveTvUserStore,
        channelsStore: ProfileLiveChannelsStore,
        hidden: HiddenChannelStore,
        sources: SourceStore,
        channels: ChannelRepository,
        link: LiveReminderLink
    ) : this(
        profileManager.storedActiveProfileId, userStore, channelsStore, hidden, sources, channels, link,
        System::currentTimeMillis
    )

    private val _card = MutableStateFlow<LiveReminderCard?>(null)
    val card: StateFlow<LiveReminderCard?> = _card.asStateFlow()

    // Fired in this process. The store drops a started reminder at its next write, so firing writes nothing.
    private val fired = HashSet<Pair<Int, LiveReminderId>>()

    /** Runs until cancelled (the app left the screen, or Who's watching or a PIN took it), which ends a card and a pending Watch too. */
    suspend fun run() {
        try {
            profileId.collectLatest { id ->
                _card.value = null
                if (id != null) remind(id)
            }
        } finally {
            _card.value = null
            link.take()
        }
    }

    private suspend fun remind(profileId: Int): Unit = coroutineScope {
        val reminders = userStore.remindersFor(profileId).stateIn(this)
        while (true) {
            val listed = reminders.value
            val now = nowMs()
            val due = listed
                .filter { it.startMs <= now && now - it.startMs <= LATE_MS && profileId to it.id !in fired }
                .sortedBy { it.startMs }
            for (reminder in due) {
                // Each at its turn: one still waiting when the app is left may show on a quick return.
                fired += profileId to reminder.id
                if (mayShow(profileId, reminder)) show(profileId, reminder)
            }
            if (due.isNotEmpty()) continue
            // Not one long wait: the wall clock can be set meanwhile.
            val wait = listed.minOfOrNull { if (it.startMs > now) it.startMs - now else RECHECK_MS } ?: RECHECK_MS
            withTimeoutOrNull(wait.coerceAtMost(RECHECK_MS)) { reminders.first { it != listed } }
        }
    }

    private suspend fun mayShow(profileId: Int, reminder: LiveReminder): Boolean {
        if (link.playing == reminder.key) return false
        // An unreadable list reads as empty: no source, no card.
        sources.load()
        if (sources.sources.value.none { it.id == reminder.sourceId }) return false
        hidden.load()
        if (hidden.unreadable || reminder.key in hidden.keys.value) return false
        return channelsStore.limitFor(profileId).first().allows(reminder.key, reminder.categories)
    }

    private suspend fun show(profileId: Int, reminder: LiveReminder) {
        val channel = channels.channels.value.firstOrNull { it.key == reminder.key }
            ?: Channel(key = reminder.key, sourceId = reminder.sourceId, name = reminder.name, streams = emptyList())
        val shown = LiveReminderCard(profileId, reminder, channel)
        _card.value = shown
        withTimeoutOrNull(CARD_MS) { card.first { it !== shown } }
        _card.value = null
    }

    /** Not now, and Back. */
    fun dismiss() {
        _card.value = null
    }

    /** Watch: Live TV opens [card]'s channel once it shows; the caller goes there. */
    fun watch(card: LiveReminderCard) {
        link.ask(LiveReminderLink.Ask(card.profileId, card.reminder.key))
        _card.value = null
    }

    internal companion object {
        const val CARD_MS = 15_000L

        /** Back in the app later than this after the start: no card. */
        const val LATE_MS = 60_000L
        const val RECHECK_MS = 30_000L
    }
}

/**
 * The reminder card over whatever Nuvio shows (stage D3). Hosted by MainActivity after its gates, so never over
 * Who's watching, a PIN or a lock. [onWatch] goes to Live TV ([openLiveTvForReminder]).
 */
@Composable
fun LiveReminderHost(onWatch: () -> Unit, viewModel: LiveReminderViewModel = hiltViewModel()) {
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(viewModel, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.run() }
    }
    val card by viewModel.card.collectAsState()
    card?.let {
        // Its own window, focus and 15 seconds for each.
        key(it) {
            LiveReminderCardView(
                card = it,
                onDismiss = viewModel::dismiss,
                onWatch = {
                    viewModel.watch(it)
                    onWatch()
                }
            )
        }
    }
}

/** `.rmc`: opens on Not now, so a stray OK changes nothing; Back is Not now. The line drains until it closes itself. */
@Composable
private fun LiveReminderCardView(card: LiveReminderCard, onDismiss: () -> Unit, onWatch: () -> Unit) {
    val marquee = NuvioTheme.marquee
    val live = marquee.liveTv
    val reminder = card.reminder
    val context = LocalContext.current
    val times = remember(context) { android.text.format.DateFormat.getTimeFormat(context) }
    val notNow = remember { FocusRequester() }
    val left = remember { Animatable(1f) }
    LaunchedEffect(Unit) { left.animateTo(0f, tween(LiveReminderViewModel.CARD_MS.toInt(), easing = LinearEasing)) }
    val name = card.channel.shownName
    MarqueeVeilDialog(onDismissRequest = onDismiss, veil = Color.Transparent, initialFocus = notNow) {
        val shape = RoundedCornerShape(16.dp)
        Column(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 44.dp, end = NuvioTheme.layout.tvSafeHorizontal)
                .width(372.dp)
                .background(CARD_FILL, shape)
                .border(1.dp, marquee.glassFill, shape)
                .padding(16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                LiveTvChannelTile(channel = card.channel, size = 44.dp, radius = 11.dp, name = name)
                Column {
                    MarqueeEyebrow(text = stringResource(R.string.live_tv_reminder_starting), accent = { live.accent })
                    Text(
                        text = reminder.title.ifEmpty { name },
                        style = NuvioTheme.textStyles.osdTitle.copy(fontWeight = FontWeight.Bold).forContent(),
                        color = NuvioPrimitives.white,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = listOfNotNull(
                            name.ifEmpty { null },
                            reminder.number.ifEmpty { null }?.let { stringResource(R.string.live_tv_channel_number, it) },
                            times.format(Date(reminder.startMs)) + "\u2013" + times.format(Date(reminder.stopMs))
                        ).joinToString(FACT_SEPARATOR, transform = ::bidiIsolate),
                        style = NuvioTheme.textStyles.caption,
                        color = marquee.onImage2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Row(modifier = Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MarqueeGlassTextButton(
                    label = stringResource(R.string.live_tv_reminder_not_now),
                    onClick = onDismiss,
                    modifier = Modifier.focusRequester(notNow),
                    height = 36.dp,
                    horizontalPadding = 18.dp,
                    textStyle = NuvioTheme.textStyles.panelButtonSmall
                )
                MarqueeGlassTextButton(
                    label = stringResource(R.string.live_tv_hint_watch),
                    onClick = onWatch,
                    height = 36.dp,
                    horizontalPadding = 18.dp,
                    textStyle = NuvioTheme.textStyles.panelButtonSmall
                )
            }
            Box(
                modifier = Modifier
                    .padding(top = 14.dp)
                    .fillMaxWidth()
                    .height(3.dp)
                    .background(NuvioPrimitives.white.copy(alpha = 0.16f), CircleShape)
                    // Read at draw: the drain redraws the line only.
                    .drawBehind {
                        val width = size.width * left.value
                        val x = if (layoutDirection == LayoutDirection.Rtl) size.width - width else 0f
                        drawRoundRect(LINE_INK, Offset(x, 0f), Size(width, size.height), CornerRadius(size.height / 2))
                    }
            )
        }
    }
}

/** `.bell`: this programme has a reminder; before its title, black on a [focused] (white) cell. */
@Composable
internal fun LiveTvReminderBell(focused: Boolean) {
    Icon(
        imageVector = Icons.Filled.Notifications,
        contentDescription = null,
        tint = if (focused) NuvioPrimitives.black else NuvioTheme.marquee.liveTv.accent,
        modifier = Modifier
            .padding(end = 4.dp)
            .size(13.dp)
    )
}

/**
 * Goes to the Live TV list or, already there, stays. From the player its stack is dropped, not kept for a later
 * return: only then is the film's ViewModel cleared, which saves the place and frees the player.
 */
internal fun openLiveTvForReminder(navController: NavHostController) {
    val route = navController.currentDestination?.route
    if (route == Screen.LiveTv.route) return
    if (route == Screen.Player.route) {
        navController.navigate(Screen.LiveTv.route) {
            popUpTo(navController.graph.startDestinationId) { saveState = false }
            launchSingleTop = true
            restoreState = true
        }
    } else {
        navigateToTopBarRoute(navController, Screen.LiveTv.route)
    }
    // The tab comes back as it was left, which may be on Sources.
    navController.popBackStack(Screen.LiveTv.route, inclusive = false)
}

private val CARD_FILL = Color(0xF00C0C0C)
private val LINE_INK = NuvioPrimitives.white.copy(alpha = 0.6f)
