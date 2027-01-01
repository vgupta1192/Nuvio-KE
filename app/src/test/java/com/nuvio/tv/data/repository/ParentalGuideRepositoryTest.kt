package com.nuvio.tv.data.repository

import com.nuvio.tv.core.di.NetworkModule
import com.nuvio.tv.data.remote.api.ImdbApiParentsGuideResponse
import com.nuvio.tv.data.remote.api.ParentalGuideApi
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import retrofit2.Response

/** Spec 162 S12 (A8 Y4-36): one breakdown without a vote count must not drop the whole guide. */
class ParentalGuideRepositoryTest {

    private val json = NetworkModule.provideWireJson()

    @Test
    fun `a severity level without a vote count does not drop the guide`() = runBlocking {
        val body = json.decodeFromString(
            ImdbApiParentsGuideResponse.serializer(),
            """
            {"parentsGuide":[
              {"category":"VIOLENCE","severityBreakdowns":[
                {"severityLevel":"none","voteCount":3},
                {"severityLevel":"mild","voteCount":10},
                {"severityLevel":"moderate","voteCount":42},
                {"severityLevel":"severe"}
              ]},
              {"category":"PROFANITY","severityBreakdowns":[
                {"severityLevel":"none","voteCount":20},
                {"severityLevel":"mild"}
              ]},
              {"category":"FRIGHTENING_INTENSE_SCENES","severityBreakdowns":[
                {"voteCount":50},
                {"severityLevel":"mild","voteCount":4}
              ]},
              {"category":"ALCOHOL_DRUGS","severityBreakdowns":[
                {"severityLevel":null,"voteCount":99},
                {"severityLevel":"none","voteCount":null},
                {"severityLevel":"severe","voteCount":7}
              ]}
            ]}
            """.trimIndent()
        )
        val api = mockk<ParentalGuideApi>()
        coEvery { api.getParentsGuide("tt1985966") } returns Response.success(body)

        val result = ParentalGuideRepository(api).getParentalGuide("tt1985966")

        assertEquals("moderate", result?.violence)
        assertNull(result?.profanity)
        assertEquals("mild", result?.frightening)
        // Explicit JSON nulls read like missing keys.
        assertEquals("severe", result?.alcohol)
    }
}
