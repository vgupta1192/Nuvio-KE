package com.nuvio.tv.ui.screens.collection

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.CollectionsDataStore
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.TestPreferencesDataStore
import com.nuvio.tv.domain.model.AddonCatalogCollectionSource
import com.nuvio.tv.domain.model.Collection
import com.nuvio.tv.domain.model.CollectionFolder
import com.nuvio.tv.domain.repository.AddonRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Spec 201 L11-02, L11-03: the editor over the real store, and what the end of the process keeps of it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CollectionEditorDraftTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val store = run {
        val factory = mockk<ProfileDataStoreFactory>()
        val backing = TestPreferencesDataStore()
        every { factory.get(any(), any()) } returns backing
        val profileManager = mockk<ProfileManager>()
        every { profileManager.activeProfileId } returns MutableStateFlow(1)
        CollectionsDataStore(mockk<Context>(relaxed = true), factory, profileManager)
    }
    private val source = AddonCatalogCollectionSource("addon", "movie", "popular")
    private val stored = Collection(
        id = "c1",
        title = "Pixar",
        folders = listOf(CollectionFolder(id = "f1", title = "Features", sources = listOf(source)))
    )

    private fun viewModel(handle: SavedStateHandle): CollectionEditorViewModel {
        val addons = mockk<AddonRepository>()
        every { addons.getInstalledAddons() } returns flowOf(emptyList())
        val layout = mockk<LayoutPreferenceDataStore>()
        every { layout.modernLandscapePostersEnabled } returns flowOf(false)
        return CollectionEditorViewModel(
            appContext = mockk(relaxed = true),
            savedStateHandle = handle,
            collectionsDataStore = store,
            addonRepository = addons,
            tmdbCollectionSourceResolver = mockk(relaxed = true),
            collectionSyncService = mockk(relaxed = true),
            layoutPreferenceDataStore = layout
        )
    }

    /** What the next process gets: the handle as Android saves it when the app goes to the background. */
    @SuppressLint("RestrictedApi")
    private fun SavedStateHandle.afterProcessEnd(): SavedStateHandle {
        savedStateProvider().saveState()
        return SavedStateHandle(keys().associateWith { get<Any?>(it) })
    }

    @Test
    fun `an edit to a collection a sync removed meanwhile is saved`() = runTest(mainDispatcherRule.dispatcher) {
        store.setCollections(listOf(stored))
        val editor = viewModel(SavedStateHandle(mapOf("collectionId" to "c1")))
        advanceUntilIdle()
        editor.setTitle("Pixar films")
        store.removeCollection("c1")

        editor.save { }
        advanceUntilIdle()

        assertEquals(listOf(stored.copy(title = "Pixar films")), store.collections.first())
    }

    @Test
    fun `an edited collection and its open folder come back after the process ended`() = runTest(mainDispatcherRule.dispatcher) {
        store.setCollections(listOf(stored))
        val handle = SavedStateHandle(mapOf("collectionId" to "c1"))
        val before = viewModel(handle)
        advanceUntilIdle()
        before.setTitle("Pixar films")
        before.editFolder("f1")
        before.updateFolderTitle("Long films")

        val again = handle.afterProcessEnd()
        // Killed once more before the form loaded: nothing is lost.
        viewModel(again)
        val after = viewModel(again.afterProcessEnd())
        advanceUntilIdle()

        val state = after.uiState.value
        assertEquals("Pixar films", state.title)
        assertEquals(stored.folders, state.folders)
        assertTrue(state.showFolderEditor)
        assertEquals("Long films", state.editingFolder?.title)
        assertEquals(listOf(source), state.editingFolder?.sources)
        assertFalse(state.isNew)
        assertTrue(after.hasUnsavedFolderChanges())
        assertTrue(after.hasUnsavedCollectionChanges())
        // The baseline is what is stored, not the draft: undoing the edits leaves nothing unsaved.
        after.cancelFolderEdit()
        after.setTitle("Pixar")
        assertFalse(after.hasUnsavedCollectionChanges())
    }

    @Test
    fun `a new collection comes back under the same id, with a folder never saved before`() = runTest(mainDispatcherRule.dispatcher) {
        val handle = SavedStateHandle()
        val before = viewModel(handle)
        advanceUntilIdle()
        before.setTitle("Mine")
        before.addFolder()

        val after = viewModel(handle.afterProcessEnd())
        advanceUntilIdle()

        val state = after.uiState.value
        assertTrue(state.isNew)
        assertEquals(before.uiState.value.collectionId, state.collectionId)
        assertEquals("Mine", state.title)
        assertEquals(before.uiState.value.editingFolder, state.editingFolder)
        assertFalse(after.hasUnsavedFolderChanges())
        after.updateFolderTitle("First")
        assertTrue(after.hasUnsavedFolderChanges())
    }

    @Test
    fun `with nothing unsaved a later start shows what is stored by then`() = runTest(mainDispatcherRule.dispatcher) {
        store.setCollections(listOf(stored))
        val handle = SavedStateHandle(mapOf("collectionId" to "c1"))
        val editor = viewModel(handle)
        advanceUntilIdle()
        editor.editFolder("f1") // just to look
        val again = handle.afterProcessEnd()
        assertTrue(again.get<Bundle>("draft")!!.isEmpty)
        store.setCollections(listOf(stored.copy(title = "From another TV")))

        val after = viewModel(again)
        advanceUntilIdle()

        assertEquals("From another TV", after.uiState.value.title)
        assertNull(after.uiState.value.editingFolder)
    }

    @Test
    fun `a draft too big for the saved state is left out`() = runTest(mainDispatcherRule.dispatcher) {
        val handle = SavedStateHandle()
        val editor = viewModel(handle)
        advanceUntilIdle()
        val random = kotlin.random.Random(1)
        editor.setTitle(String(CharArray(400_000) { ' ' + random.nextInt(90) }))

        assertTrue(handle.afterProcessEnd().get<Bundle>("draft")!!.isEmpty)
    }
}
