package com.nuvio.tv.data.local

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.domain.model.UserProfile
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Spec 201 L14-03: the profile list has a shadow copy, recovers from it, and a sign-out leaves none behind. */
class ProfileDataStoreTest {

    @get:Rule
    val tmpFolder = TemporaryFolder()

    private val household = listOf(
        UserProfile(id = 1, name = "Arshad", avatarColorHex = "#1E88E5"),
        UserProfile(id = 2, name = "Sara", avatarColorHex = "#C2185B")
    )

    private val filesDir: File by lazy { tmpFolder.newFolder("files") }
    private val main get() = File(filesDir, "datastore/profile_settings.preferences_pb")
    private val shadow get() = File(filesDir, "datastore/profile_settings.preferences_pb.bak")

    private fun factory(): ProfileDataStoreFactory {
        val context = mockk<Context>()
        every { context.filesDir } returns filesDir
        every { context.applicationContext } returns context
        return ProfileDataStoreFactory(context)
    }

    private fun store(factory: ProfileDataStoreFactory) = ProfileDataStore(mockk(), Json, factory)

    /** A main file holding the household, written by the app's own store (its scope is left behind with its folder). */
    private fun savedHousehold(): ByteArray = runBlocking {
        val seedDir = tmpFolder.newFolder("seed")
        val context = mockk<Context>()
        every { context.filesDir } returns seedDir
        every { context.applicationContext } returns context
        ProfileDataStore(mockk(), Json, ProfileDataStoreFactory(context)).replaceAllProfiles(household)
        File(seedDir, "datastore/profile_settings.preferences_pb").readBytes()
    }

    @Test
    fun `a damaged profile list comes back from its shadow copy`() = runBlocking {
        val saved = savedHousehold()
        main.parentFile!!.mkdirs()
        main.writeBytes(byteArrayOf(-1, -2, -3, -4))
        shadow.writeBytes(saved)

        assertEquals(household, store(factory()).profilesList.first())
        assertArrayEquals(saved, main.readBytes())
    }

    @Test
    fun `an edit leaves a shadow copy and clearAll takes it away`() = runBlocking {
        val factory = factory()
        val store = store(factory)
        store.replaceAllProfiles(household)
        factory.writeShadowCopy("profile_settings")
        assertTrue(shadow.exists())

        store.clearAll()

        assertFalse(shadow.exists())
    }

    @Test
    fun `the sign-out sweep of profile data leaves the profile list to clearAll`() = runBlocking {
        val factory = factory()
        val store = store(factory)
        store.replaceAllProfiles(household)
        val feature = factory.get(2, "s201_feat")
        feature.edit { it[stringPreferencesKey("k")] = "account data" }

        factory.clearProfileScopedData()

        assertEquals(household, store.profilesList.first())
        assertTrue(feature.data.first().asMap().isEmpty())
    }

    @Test
    fun `a profile list lost for good is not reported as a reset settings store`() = runBlocking {
        main.parentFile!!.mkdirs()
        main.writeBytes(byteArrayOf(-1, -2, -3, -4))
        val factory = factory()

        assertFalse(store(factory).hasEverSelectedProfile.first())

        assertEquals(emptySet<String>(), factory.corruptedFileNames)
    }
}
