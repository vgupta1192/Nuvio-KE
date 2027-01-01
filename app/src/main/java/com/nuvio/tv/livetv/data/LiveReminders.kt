package com.nuvio.tv.livetv.data

import com.nuvio.tv.data.local.localStoreJson
import com.nuvio.tv.livetv.parse.EpgProgramme
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.time.ZoneId
import kotlin.math.abs

/** What a reminder is known by: its channel and the programme's start, so one time on one channel has one reminder. */
data class LiveReminderId(val key: String, val startMs: Long)

/**
 * A programme a profile asked to be told about (Spec 225 D4). It carries what the card shows and what decides
 * whether it may show ([sourceId], [categories] as a channel limit's ticks use them), so nothing is loaded in the
 * middle of a film. Texts are free of addresses ([LiveReminders.addressFree]).
 */
@Serializable
data class LiveReminder(
    val key: String,
    val sourceId: String,
    val startMs: Long,
    val stopMs: Long,
    val title: String = "",
    val name: String = "",
    val number: String = "",
    val categories: Set<String> = emptySet()
) {
    val id: LiveReminderId get() = LiveReminderId(key, startMs)
}

/** Pure rules of a profile's reminder list (Spec 225 D4, D9). */
internal object LiveReminders {
    const val MAX = 50

    /** Longer than any title or name worth reading; the guide and the playlist are untrusted. */
    private const val MAX_TEXT = 200

    private val SERIALIZER = ListSerializer(LiveReminder.serializer())

    fun encode(reminders: List<LiveReminder>): String = localStoreJson.encodeToString(SERIALIZER, reminders)

    /** Null when [raw] is not a reminder list. */
    fun decodeOrNull(raw: String): List<LiveReminder>? = try {
        val hash = AddressHash()
        localStoreJson.decodeFromString(SERIALIZER, raw)
            .map { addressFree(it, hash) }
            .filter { it.key.isNotBlank() && it.stopMs > it.startMs }
            .distinctBy { it.id }
            .take(MAX)
    } catch (_: IllegalArgumentException) {
        // SerializationException included (it extends IllegalArgumentException).
        null
    }

    /** [r] without an address: they carry logins, and this list is in backups (Spec 220 D11). */
    fun addressFree(r: LiveReminder, hash: AddressHash = AddressHash()): LiveReminder = r.copy(
        key = addressFreeKey(r.key, hash),
        title = text(r.title),
        name = text(r.name),
        number = text(r.number),
        // One left out can only keep a card away.
        categories = r.categories.filterTo(LinkedHashSet()) { "://" !in it }
    )

    private fun text(raw: String): String = if ("://" in raw) "" else raw.take(MAX_TEXT)

    /** [reminders] without the one at [reminder]'s channel and time, or with [reminder] added while there is room. */
    fun toggled(reminders: List<LiveReminder>, reminder: LiveReminder): List<LiveReminder> {
        val others = reminders.filter { it.id != reminder.id }
        return when {
            others.size < reminders.size -> others
            reminders.size >= MAX -> reminders
            else -> reminders + reminder
        }
    }

    /**
     * The reminders the guide has moved, by their old id: the same title at another time that local day (the
     * nearest one that no reminder holds), or with another end. A programme the guide dropped or renamed keeps its
     * reminder as it is (D9), and so does one moved to a time already past: a later repeat is not it. [programmes] is a channel's guide, null without one.
     */
    fun moved(
        reminders: List<LiveReminder>,
        nowMs: Long,
        zone: ZoneId,
        programmes: (key: String) -> List<EpgProgramme>?
    ): Map<LiveReminderId, LiveReminder> {
        val held = reminders.mapTo(HashSet()) { it.id }
        val out = LinkedHashMap<LiveReminderId, LiveReminder>()
        for (r in reminders) {
            if (r.startMs <= nowMs || r.title.isEmpty()) continue
            val sameTitle = programmes(r.key).orEmpty().filter { text(it.title) == r.title }
            val day = localDayStartMs(r.startMs, zone)
            val match = sameTitle.firstOrNull { it.startMs == r.startMs }
                ?: sameTitle
                    .filter { localDayStartMs(it.startMs, zone) == day && LiveReminderId(r.key, it.startMs) !in held }
                    .minByOrNull { abs(it.startMs - r.startMs) }
                ?: continue
            if (match.startMs <= nowMs || (match.startMs == r.startMs && match.stopMs == r.stopMs)) continue
            val to = r.copy(startMs = match.startMs, stopMs = match.stopMs)
            held += to.id
            out[r.id] = to
        }
        return out
    }
}
