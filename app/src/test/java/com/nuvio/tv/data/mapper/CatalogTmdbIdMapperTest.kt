package com.nuvio.tv.data.mapper

import com.nuvio.tv.core.di.NetworkModule
import com.nuvio.tv.data.remote.dto.CatalogResponseDto
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Spec 168 H2/H1: a catalog row's `_tmdbId` and `keywords` (untrusted addon input) become MetaPreview.tmdbId and
 * tmdbKeywordNames, any shape tolerated; a keyword list that cannot be read whole is dropped (fail closed).
 */
class CatalogTmdbIdMapperTest {

    private val json = NetworkModule.provideWireJson()

    private fun decode(payload: String) =
        json.decodeFromString<CatalogResponseDto>(payload).metas.filterNotNull().map { it.toDomainOrNull("movie")!! }

    @Test
    fun `a positive number or numeric string is kept, every other shape is null`() {
        val items = decode(
            """
            {"metas":[
              {"id":"tt1","name":"Number","_tmdbId":603},
              {"id":"tt2","name":"String","_tmdbId":" 1399 "},
              {"id":"tt3","name":"Absent"},
              {"id":"tt4","name":"Null","_tmdbId":null},
              {"id":"tt5","name":"Zero","_tmdbId":0},
              {"id":"tt6","name":"Negative","_tmdbId":-4},
              {"id":"tt7","name":"Text","_tmdbId":"abc"},
              {"id":"tt8","name":"Object","_tmdbId":{"id":5}},
              {"id":"tt9","name":"Array","_tmdbId":[5]},
              {"id":"tt10","name":"Fraction","_tmdbId":5.5},
              {"id":"tt11","name":"Too big","_tmdbId":99999999999}
            ]}
            """.trimIndent()
        )
        assertEquals(listOf(603, 1399, null, null, null, null, null, null, null, null, null), items.map { it.tmdbId })
    }

    @Test
    fun `keyword names are kept trimmed, a list not readable whole, or empty, is null`() {
        val long = "k".repeat(101)
        val many = (1..201).joinToString(",") { "\"k$it\"" }
        val items = decode(
            """
            {"metas":[
              {"id":"tt1","name":"List","keywords":[" Paris, France ","sequel",""]},
              {"id":"tt2","name":"Absent"},
              {"id":"tt3","name":"Empty","keywords":[]},
              {"id":"tt4","name":"Blank only","keywords":["  "]},
              {"id":"tt5","name":"Mixed","keywords":["a",5]},
              {"id":"tt6","name":"Objects","keywords":[{"id":1,"name":"a"}]},
              {"id":"tt7","name":"String","keywords":"a, b"},
              {"id":"tt8","name":"Too long","keywords":["$long"]},
              {"id":"tt9","name":"Too many","keywords":[$many]},
              {"id":"tt10","name":"Null entry","keywords":["a",null]}
            ]}
            """.trimIndent()
        )
        assertEquals(
            listOf(listOf("Paris, France", "sequel"), null, null, null, null, null, null, null, null, null),
            items.map { it.tmdbKeywordNames }
        )
    }

    @Test
    fun `the id and keywords survive a disk-cache round trip of the row`() {
        val response = json.decodeFromString<CatalogResponseDto>("""{"metas":[{"id":"tt1","name":"A","_tmdbId":603,"keywords":["sequel"]}]}""")
        val again = json.decodeFromString<CatalogResponseDto>(json.encodeToString(CatalogResponseDto.serializer(), response))
        val item = again.metas.single()!!.toDomainOrNull("movie")!!
        assertEquals(603, item.tmdbId)
        assertEquals(listOf("sequel"), item.tmdbKeywordNames)
    }
}
