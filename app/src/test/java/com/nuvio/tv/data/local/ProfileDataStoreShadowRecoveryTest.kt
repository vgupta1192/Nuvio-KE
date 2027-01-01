package com.nuvio.tv.data.local

import android.content.Context
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Spec 180 S2: the shadow-copy skip keeps the factory's recovery from a corrupt main file. */
class ProfileDataStoreShadowRecoveryTest {

    @get:Rule
    val tmpFolder = TemporaryFolder()

    private val key = stringPreferencesKey("k")

    @Test
    fun `a corrupt main file recovers from the shadow copy`() = runBlocking {
        val filesDir = tmpFolder.newFolder("files")
        val dataStoreDir = File(filesDir, "datastore").apply { mkdirs() }
        File(dataStoreDir, "s180_feat.preferences_pb").writeBytes(byteArrayOf(-1, -2, -3, -4))
        val bak = File(dataStoreDir, "s180_feat.preferences_pb.bak")
        bak.outputStream().use { out ->
            val buffer = okio.Buffer()
            PreferencesSerializer.writeTo(mutablePreferencesOf(key to "kept"), buffer)
            out.write(buffer.readByteArray())
        }
        val context = mockk<Context>()
        every { context.filesDir } returns filesDir
        every { context.applicationContext } returns context

        val factory = ProfileDataStoreFactory(context)
        val prefs = factory.get(1, "s180_feat").data.first()

        assertEquals("kept", prefs[key])
        assertEquals(emptySet<String>(), factory.corruptedFileNames)
    }
}
