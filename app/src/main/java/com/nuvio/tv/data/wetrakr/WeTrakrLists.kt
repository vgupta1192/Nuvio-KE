package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.core.tracking.parseTrackingExternalIds
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** A free account's item cap per list (API Lists › Quotas, read 2026-12-03); VIP's figure is not enforced. */
internal const val WETRAKR_FREE_LIST_ITEMS = 250

/**
 * One of the user's own static WeTrakr lists as the detail Lists panel shows it (Spec 166 W3d, mockup F4). [itemLimit]:
 * the free plan's cap, null on VIP (no cap enforced).
 */
data class WeTrakrOwnList(val id: Long, val name: String, val itemCount: Int, val itemLimit: Int?)

/** The panel's read: the title's WeTrakr id and type, the own static lists that take it, and those holding it. */
data class WeTrakrListsRead(
    val wetrakrId: Long,
    val movie: Boolean,
    val lists: List<WeTrakrOwnList>,
    val membership: Set<Long>
)

/**
 * The detail Lists panel's WeTrakr side (Spec 166 W3d, D5; API Sync › Lists read 2026-12-03). Nothing is read until the
 * panel opens (no chip in F4, so a page view costs no call, D19 b). One read: the title's WeTrakr id (the synced
 * snapshot's, else `GET /media/external/...`), then `GET /sync/lists/item/{movie|show}/{id}`, WeTrakr's own "add to list"
 * picker call, which lists the user's writable lists (own and collaborated; dynamic ones left out) each with `included`.
 * Kept: the lists the user owns and the plan has not locked (F4: other people's lists change on WeTrakr; a locked list
 * refuses writes). A write is one `POST /sync/lists/{id}/items` or `/items/remove` by WeTrakr id; `420` (list full) and
 * `426` (VIP only) come back as [WeTrakrApiException] for the caller's F5 toast and pause nothing ([WeTrakrQuota]).
 */
class WeTrakrLists(
    private val session: WeTrakrSession,
    private val store: WeTrakrSyncStore
) {
    /** Throws [WeTrakrUnmatchableException] for a title WeTrakr does not know, any other [WeTrakrException] as sent. */
    suspend fun read(profileId: Int, itemId: String, itemType: String): WeTrakrListsRead {
        val movie = isWeTrakrMovieType(itemType)
        val type = if (movie) WeTrakrMediaType.MOVIE else WeTrakrMediaType.SHOW
        val wetrakrId = knownId(profileId, itemId, type) ?: lookup(profileId, itemId, type) ?: throw WeTrakrUnmatchableException()
        val reply = session.call(profileId, WeTrakrRequest(WeTrakrHttpMethod.GET, "/sync/lists/item/${type.target}/$wetrakrId"))
        val rows = weTrakrPickerLists(reply.body)
        return WeTrakrListsRead(
            wetrakrId = wetrakrId,
            movie = movie,
            lists = rows.map { it.list },
            membership = rows.filter { it.included }.mapTo(linkedSetOf()) { it.list.id }
        )
    }

    /**
     * Puts the title on list [listId] ([on]) or takes it off. Confirmed only by a Batch Result object (R1: a reshaped
     * reply fails closed) that names nothing not found ([WeTrakrUnmatchableException]). Its `errored` is not read: the
     * documented case is "already in it", where the wanted state holds.
     */
    suspend fun setOnList(profileId: Int, listId: Long, wetrakrId: Long, movie: Boolean, on: Boolean) {
        val reply = session.call(profileId, weTrakrListItemRequest(listId, wetrakrId, movie, on))
        if (!isJsonObject(reply.body)) throw WeTrakrException("WeTrakr list write reply unreadable")
        if (weTrakrNotFoundCount(reply.body) > 0) throw WeTrakrUnmatchableException()
    }

    /** The WeTrakr id the synced snapshot already holds for the title (no call). */
    private suspend fun knownId(profileId: Int, itemId: String, type: WeTrakrMediaType): Long? {
        val snapshot = store.get(profileId) ?: return null
        val ids = parseTrackingExternalIds(itemId).toWeTrakrIds() ?: return null
        return WeTrakrTitleIndex(snapshot).resolve(type, ids).wetrakr
    }

    /** `GET /media/external/{imdb|tmdb|tvdb}/{id}?type=`: the media id, or null when WeTrakr does not know it (404). */
    private suspend fun lookup(profileId: Int, itemId: String, type: WeTrakrMediaType): Long? {
        val (source, id) = weTrakrLookup(itemId) ?: return null
        val reply = try {
            session.call(
                profileId,
                WeTrakrRequest(WeTrakrHttpMethod.GET, "/media/external/$source/$id", mapOf("type" to type.target))
            )
        } catch (failure: WeTrakrApiException) {
            if (failure.status == 404) return null
            throw failure
        }
        return weTrakrMediaId(reply.body)
    }
}

private val WeTrakrMediaType.target: String get() = if (this == WeTrakrMediaType.MOVIE) "movie" else "show"

/** One picker row: an own, unlocked static list and whether it holds the title. */
internal data class WeTrakrPickerList(val list: WeTrakrOwnList, val included: Boolean)

/**
 * The picker reply's rows the panel can write to, in WeTrakr's order: left out are a dynamic one, a locked one, one owned
 * by someone else (`permissions.is_owner` false), and one without an id or name. A reply that is no array throws.
 */
internal fun weTrakrPickerLists(body: String): List<WeTrakrPickerList> = weTrakrRows(body).mapNotNull { row ->
    val id = row.number("id")?.takeIf { it > 0 } ?: return@mapNotNull null
    val name = row.text("name") ?: return@mapNotNull null
    if (row.text("kind") == "dynamic" || row.flag("locked") == true) return@mapNotNull null
    if ((row["permissions"] as? JsonObject)?.flag("is_owner") == false) return@mapNotNull null
    val count = (row.number("items_count") ?: row.number("total_items"))?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt() ?: 0
    val vip = (row["owner"] as? JsonObject)?.text("plan") == "vip"
    WeTrakrPickerList(
        WeTrakrOwnList(id, name, count, itemLimit = if (vip) null else WETRAKR_FREE_LIST_ITEMS),
        included = row.flag("included") == true
    )
}.distinctBy { it.list.id }

/** `{"movies"|"shows": [{"id": N}]}` to `/sync/lists/{listId}/items`, or `/items/remove` to take it off. */
internal fun weTrakrListItemRequest(listId: Long, wetrakrId: Long, movie: Boolean, on: Boolean): WeTrakrRequest {
    val body = buildJsonObject {
        putJsonArray(if (movie) "movies" else "shows") { add(buildJsonObject { put("id", wetrakrId) }) }
    }
    val path = if (on) "/sync/lists/$listId/items" else "/sync/lists/$listId/items/remove"
    return WeTrakrRequest(WeTrakrHttpMethod.POST, path, jsonBody = body.toString())
}

private fun isJsonObject(body: String): Boolean = try {
    weTrakrJson.parseToJsonElement(body) is JsonObject
} catch (_: IllegalArgumentException) {
    false
}

private fun JsonObject.primitive(name: String): JsonPrimitive? = (this[name] as? JsonPrimitive)?.takeIf { it !is JsonNull }

private fun JsonObject.text(name: String): String? =
    primitive(name)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_NAME }

private fun JsonObject.number(name: String): Long? = primitive(name)?.let { it.longOrNull ?: it.contentOrNull?.trim()?.toLongOrNull() }

private fun JsonObject.flag(name: String): Boolean? = primitive(name)?.booleanOrNull

private const val MAX_NAME = 200
