package com.nuvio.tv.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Spec 217 X1-03: a store's edit block leaves the caller's thread, and writes keep the caller's order. */
class ProfileDataStoreEditThreadTest {

    @get:Rule
    val tmpFolder = TemporaryFolder()

    private val key = stringPreferencesKey("k")

    private fun store(): DataStore<Preferences> {
        val filesDir = tmpFolder.newFolder("files")
        File(filesDir, "datastore").mkdirs()
        val context = mockk<Context>()
        every { context.filesDir } returns filesDir
        every { context.applicationContext } returns context
        return ProfileDataStoreFactory(context).get(1, "s217_edit")
    }

    @Test
    fun `an edit block runs off the calling thread`() = runBlocking {
        var blockThread: Thread? = null

        val written = store().edit {
            blockThread = Thread.currentThread()
            it[key] = "v"
        }

        assertNotSame(Thread.currentThread(), blockThread)
        assertEquals("v", written[key])
    }

    @Test
    fun `writes one thread starts back to back land in that order`() = runBlocking {
        val store = store()
        store.data.first()

        List(200) { n ->
            launch(start = CoroutineStart.UNDISPATCHED) { store.edit { it[key] = it[key].orEmpty() + "$n," } }
        }.joinAll()

        assertEquals((0 until 200).joinToString("") { "$it," }, store.data.first()[key])
    }

    @Test
    fun `a failing edit block reaches the caller and keeps the stored value`() = runBlocking {
        val store = store()
        store.edit { it[key] = "kept" }

        val failure = runCatching { store.edit { throw IOException("no") } }.exceptionOrNull()

        assertTrue(failure is IOException)
        assertEquals("kept", store.data.first()[key])
    }
}
