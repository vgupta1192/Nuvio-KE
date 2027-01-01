package com.nuvio.tv.ui.screens.calendar

import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.contentfilter.ActiveContentFilter
import com.nuvio.tv.core.contentfilter.ActiveFilter
import com.nuvio.tv.core.contentfilter.TagState
import com.nuvio.tv.core.contentfilter.TitleTagLookup
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.profile.ActiveRatingCap
import com.nuvio.tv.domain.contentfilter.ContentFilter
import com.nuvio.tv.domain.contentfilter.FilterPack
import com.nuvio.tv.domain.contentfilter.PackWord
import com.nuvio.tv.domain.model.ContentRatingCap
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.repository.MetaRepository
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import com.nuvio.tv.core.calendar.CalendarCacheSnapshot
import com.nuvio.tv.core.calendar.CalendarLoadResult
import com.nuvio.tv.core.calendar.CalendarRepository
import com.nuvio.tv.core.calendar.SimklCalendarEntry
import com.nuvio.tv.core.calendar.SimklCalendarParser
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.WatchedItem
import com.nuvio.tv.domain.repository.LibraryRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CalendarViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private val nowEpochMs = Instant.parse("2026-12-05T12:00:00Z").toEpochMilli()
    private val horizonEndEpochMs = Instant.parse("2027-01-06T12:00:00Z").toEpochMilli()

    private lateinit var calendarRepository: CalendarRepository
    private lateinit var libraryRepository: LibraryRepository
    private lateinit var watchProgressRepository: WatchProgressRepository
    private lateinit var profileManager: ProfileManager

    private val metaRepository = mockk<MetaRepository>()
    private val activeRatingCap = mockk<ActiveRatingCap>()
    private val activeContentFilter = mockk<ActiveContentFilter>()
    private val titleTagLookup = mockk<TitleTagLookup>()
    private val filterChanges = MutableSharedFlow<Unit>(replay = 1)
    private var now = nowEpochMs

    private lateinit var activeProfileId: MutableStateFlow<Int>
    private lateinit var libraryItems: MutableStateFlow<List<LibraryEntry>>
    private lateinit var allProgress: MutableStateFlow<List<WatchProgress>>
    private lateinit var watchedItems: MutableStateFlow<List<WatchedItem>>

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        calendarRepository = mockk()
        libraryRepository = mockk()
        watchProgressRepository = mockk()
        profileManager = mockk()

        activeProfileId = MutableStateFlow(1)
        libraryItems = MutableStateFlow(emptyList())
        allProgress = MutableStateFlow(emptyList())
        watchedItems = MutableStateFlow(emptyList())

        every { profileManager.activeProfileId } returns activeProfileId
        coEvery { activeRatingCap.current() } returns null
        coEvery { activeContentFilter.current() } returns null
        filterChanges.tryEmit(Unit)
        every { activeContentFilter.settingsChanges() } returns filterChanges
        every { titleTagLookup.state(any()) } returns TagState.WordsOnly
        every { titleTagLookup.tmdbKey(any()) } returns null
        every { titleTagLookup.changes } returns MutableSharedFlow()
        every { libraryRepository.libraryItems } returns libraryItems
        every { watchProgressRepository.allProgress } returns allProgress
        every { watchProgressRepository.watchedItems } returns watchedItems
        coEvery { watchProgressRepository.getWatchedShowEpisodes() } returns emptyMap()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createViewModel(): CalendarViewModel = CalendarViewModel(
        calendarRepository = calendarRepository,
        libraryRepository = libraryRepository,
        watchProgressRepository = watchProgressRepository,
        profileManager = profileManager,
        metaRepository = metaRepository,
        activeRatingCap = activeRatingCap,
        activeContentFilter = activeContentFilter,
        titleTagLookup = titleTagLookup,
        computeDispatcher = testDispatcher,
        nowProvider = { now },
        zoneIdProvider = { ZoneOffset.UTC }
    )

    @Test
    fun `emits Loading on startup, while retry is in flight, and across a profile switch`() = runTest(testDispatcher) {
        libraryItems.value = listOf(librarySeries(id = "tt1000001", name = "Sintel"))
        val initialDeferred = CompletableDeferred<CalendarLoadResult>()
        val retryDeferred = CompletableDeferred<CalendarLoadResult>()
        val profile2Deferred = CompletableDeferred<CalendarLoadResult>()

        coEvery { calendarRepository.getOrRefresh(1) } coAnswers { initialDeferred.await() }
        coEvery { calendarRepository.refresh(1, force = true) } coAnswers { retryDeferred.await() }
        coEvery { calendarRepository.getOrRefresh(2) } coAnswers { profile2Deferred.await() }

        val vm = createViewModel()
        assertEquals(CalendarUiState.Loading, vm.uiState.value)
        runCurrent()
        assertEquals(CalendarUiState.Loading, vm.uiState.value)

        initialDeferred.complete(
            CalendarLoadResult.Error(cause = IOException("offline"), cachedSnapshot = null)
        )
        advanceUntilIdle()
        assertTrue(vm.uiState.value is CalendarUiState.Error)

        vm.retry()
        runCurrent()
        assertEquals(CalendarUiState.Loading, vm.uiState.value)

        retryDeferred.complete(
            CalendarLoadResult.Ready(
                snapshot = snapshotWith(sampleEntry(imdbId = "tt1000001")),
                fromCache = false,
                stale = false
            )
        )
        advanceUntilIdle()
        assertTrue(vm.uiState.value is CalendarUiState.Content)

        activeProfileId.value = 2
        runCurrent()
        assertEquals(CalendarUiState.Loading, vm.uiState.value)

        profile2Deferred.complete(
            CalendarLoadResult.Ready(snapshot = snapshotWith(), fromCache = false, stale = false)
        )
        advanceUntilIdle()
        assertEquals(CalendarUiState.EmptyNothingAhead, vm.uiState.value)
    }

    @Test
    fun `empty follow set maps to EmptyNoSeries`() = runTest(testDispatcher) {
        coEvery { calendarRepository.getOrRefresh(1) } returns CalendarLoadResult.Ready(
            snapshot = snapshotWith(sampleEntry()),
            fromCache = true,
            stale = false
        )

        val vm = createViewModel()
        advanceUntilIdle()

        assertEquals(CalendarUiState.EmptyNoSeries, vm.uiState.value)
    }

    @Test
    fun `followed series with no scheduled episodes maps to EmptyNothingAhead`() = runTest(testDispatcher) {
        libraryItems.value = listOf(librarySeries(id = "tt9999999", name = "Quiet Show"))
        coEvery { calendarRepository.getOrRefresh(1) } returns CalendarLoadResult.Ready(
            snapshot = snapshotWith(sampleEntry(imdbId = "tt1000001")),
            fromCache = false,
            stale = false
        )

        val vm = createViewModel()
        advanceUntilIdle()

        assertEquals(CalendarUiState.EmptyNothingAhead, vm.uiState.value)
    }

    @Test
    fun `failed fetch with no cache maps to Error and retry forces refresh`() = runTest(testDispatcher) {
        libraryItems.value = listOf(librarySeries(id = "tt1000001", name = "Sintel"))
        coEvery { calendarRepository.getOrRefresh(1) } returns CalendarLoadResult.Error(
            cause = IOException("network down"),
            cachedSnapshot = null
        )
        coEvery { calendarRepository.refresh(1, force = true) } returns CalendarLoadResult.Ready(
            snapshot = snapshotWith(sampleEntry(imdbId = "tt1000001")),
            fromCache = false,
            stale = false
        )

        val vm = createViewModel()
        advanceUntilIdle()

        val errorState = vm.uiState.value
        assertTrue(errorState is CalendarUiState.Error)
        assertEquals("network down", (errorState as CalendarUiState.Error).message)

        vm.retry()
        advanceUntilIdle()

        val contentState = vm.uiState.value
        assertTrue(contentState is CalendarUiState.Content)
        assertEquals(1, (contentState as CalendarUiState.Content).agenda.days.size)
        coVerify(exactly = 1) { calendarRepository.refresh(1, force = true) }
    }

    @Test
    fun `failed fetch with stale cached snapshot still shows Content`() = runTest(testDispatcher) {
        libraryItems.value = listOf(librarySeries(id = "tt1000001", name = "Sintel"))
        coEvery { calendarRepository.getOrRefresh(1) } returns CalendarLoadResult.Error(
            cause = IOException("offline"),
            cachedSnapshot = snapshotWith(sampleEntry(imdbId = "tt1000001"))
        )

        val vm = createViewModel()
        advanceUntilIdle()

        val contentState = vm.uiState.value
        assertTrue(contentState is CalendarUiState.Content)
        assertEquals(1, (contentState as CalendarUiState.Content).agenda.days.size)
    }

    @Test
    fun `profile change reloads calendar for the new profile`() = runTest(testDispatcher) {
        libraryItems.value = listOf(librarySeries(id = "tt1000001", name = "Sintel"))
        coEvery { calendarRepository.getOrRefresh(1) } returns CalendarLoadResult.Ready(
            snapshot = snapshotWith(sampleEntry(imdbId = "tt1000001")),
            fromCache = true,
            stale = false
        )
        coEvery { calendarRepository.getOrRefresh(2) } returns CalendarLoadResult.Ready(
            snapshot = snapshotWith(),
            fromCache = false,
            stale = false
        )

        val vm = createViewModel()
        advanceUntilIdle()
        assertTrue(vm.uiState.value is CalendarUiState.Content)

        activeProfileId.value = 2
        advanceUntilIdle()

        assertEquals(CalendarUiState.EmptyNothingAhead, vm.uiState.value)
        coVerify(exactly = 1) { calendarRepository.getOrRefresh(1) }
        coVerify(exactly = 1) { calendarRepository.getOrRefresh(2) }
    }

    @Test
    fun `retry issued for the old profile does not force or clobber the new profile load`() = runTest(testDispatcher) {
        libraryItems.value = listOf(librarySeries(id = "tt1000001", name = "Sintel"))
        val retryProfile1 = CompletableDeferred<CalendarLoadResult>()

        coEvery { calendarRepository.getOrRefresh(1) } returns CalendarLoadResult.Error(
            cause = IOException("offline"),
            cachedSnapshot = null
        )
        coEvery { calendarRepository.refresh(1, force = true) } coAnswers { retryProfile1.await() }
        coEvery { calendarRepository.getOrRefresh(2) } returns CalendarLoadResult.Ready(
            snapshot = snapshotWith(),
            fromCache = true,
            stale = false
        )

        val vm = createViewModel()
        advanceUntilIdle()
        assertTrue(vm.uiState.value is CalendarUiState.Error)

        // Start a retry on profile 1, then switch to profile 2 while it is in flight.
        vm.retry()
        runCurrent()
        assertEquals(CalendarUiState.Loading, vm.uiState.value)

        activeProfileId.value = 2
        advanceUntilIdle()
        assertEquals(CalendarUiState.EmptyNothingAhead, vm.uiState.value)

        // Completing the old profile's retry must not overwrite profile 2's state.
        retryProfile1.complete(
            CalendarLoadResult.Ready(
                snapshot = snapshotWith(sampleEntry(imdbId = "tt1000001")),
                fromCache = false,
                stale = false
            )
        )
        advanceUntilIdle()
        assertEquals(CalendarUiState.EmptyNothingAhead, vm.uiState.value)
        coVerify(exactly = 0) { calendarRepository.refresh(2, force = true) }
        coVerify(exactly = 1) { calendarRepository.getOrRefresh(2) }
    }

    @Test
    fun `retry issued immediately before a profile switch does not force-refresh the new profile`() = runTest(testDispatcher) {
        libraryItems.value = listOf(librarySeries(id = "tt1000001", name = "Sintel"))
        coEvery { calendarRepository.getOrRefresh(1) } returns CalendarLoadResult.Error(
            cause = IOException("offline"),
            cachedSnapshot = null
        )
        coEvery { calendarRepository.getOrRefresh(2) } returns CalendarLoadResult.Ready(
            snapshot = snapshotWith(),
            fromCache = true,
            stale = false
        )

        val vm = createViewModel()
        advanceUntilIdle()

        // Both mutations happen before the collector resumes.
        vm.retry()
        activeProfileId.value = 2
        advanceUntilIdle()

        assertEquals(CalendarUiState.EmptyNothingAhead, vm.uiState.value)
        coVerify(exactly = 0) { calendarRepository.refresh(2, force = true) }
        coVerify(exactly = 1) { calendarRepository.getOrRefresh(2) }
    }

    @Test
    fun `retry issued for profile 2 does not force or clobber switch back to profile 1`() = runTest(testDispatcher) {
        activeProfileId.value = 2
        libraryItems.value = listOf(librarySeries(id = "tt1000001", name = "Sintel"))
        val retryProfile2 = CompletableDeferred<CalendarLoadResult>()

        coEvery { calendarRepository.getOrRefresh(2) } returns CalendarLoadResult.Error(
            cause = IOException("offline"),
            cachedSnapshot = null
        )
        coEvery { calendarRepository.refresh(2, force = true) } coAnswers { retryProfile2.await() }
        coEvery { calendarRepository.getOrRefresh(1) } returns CalendarLoadResult.Ready(
            snapshot = snapshotWith(),
            fromCache = true,
            stale = false
        )

        val vm = createViewModel()
        advanceUntilIdle()
        assertTrue(vm.uiState.value is CalendarUiState.Error)

        vm.retry()
        runCurrent()
        assertEquals(CalendarUiState.Loading, vm.uiState.value)

        activeProfileId.value = 1
        advanceUntilIdle()
        assertEquals(CalendarUiState.EmptyNothingAhead, vm.uiState.value)

        retryProfile2.complete(
            CalendarLoadResult.Ready(
                snapshot = snapshotWith(sampleEntry(imdbId = "tt1000001")),
                fromCache = false,
                stale = false
            )
        )
        advanceUntilIdle()
        assertEquals(CalendarUiState.EmptyNothingAhead, vm.uiState.value)
        coVerify(exactly = 0) { calendarRepository.refresh(1, force = true) }
        coVerify(exactly = 1) { calendarRepository.getOrRefresh(1) }
    }

    @Test
    fun `retry issued immediately before switching from profile 2 to profile 1 does not force-refresh profile 1`() = runTest(testDispatcher) {
        activeProfileId.value = 2
        libraryItems.value = listOf(librarySeries(id = "tt1000001", name = "Sintel"))
        coEvery { calendarRepository.getOrRefresh(2) } returns CalendarLoadResult.Error(
            cause = IOException("offline"),
            cachedSnapshot = null
        )
        coEvery { calendarRepository.getOrRefresh(1) } returns CalendarLoadResult.Ready(
            snapshot = snapshotWith(),
            fromCache = true,
            stale = false
        )

        val vm = createViewModel()
        advanceUntilIdle()

        vm.retry()
        activeProfileId.value = 1
        advanceUntilIdle()

        assertEquals(CalendarUiState.EmptyNothingAhead, vm.uiState.value)
        coVerify(exactly = 0) { calendarRepository.refresh(1, force = true) }
        coVerify(exactly = 1) { calendarRepository.getOrRefresh(1) }
    }

    @Test
    fun `library, watch progress, and watched item updates re-derive the agenda reactively`() = runTest(testDispatcher) {
        coEvery { calendarRepository.getOrRefresh(1) } returns CalendarLoadResult.Ready(
            snapshot = snapshotWith(
                sampleEntry(imdbId = "tt1000001", showTitle = "Sintel", season = 1, episode = 1),
                sampleEntry(imdbId = "tt2000002", showTitle = "Spring", season = 1, episode = 2)
            ),
            fromCache = true,
            stale = false
        )

        val vm = createViewModel()
        advanceUntilIdle()
        assertEquals(CalendarUiState.EmptyNoSeries, vm.uiState.value)

        // 1. Adding a library series re-derives Content without manual retry.
        libraryItems.value = listOf(librarySeries(id = "tt1000001", name = "Sintel"))
        advanceUntilIdle()
        val afterLibrary = vm.uiState.value as CalendarUiState.Content
        assertEquals(listOf("tt1000001"), afterLibrary.agenda.days.single().episodes.map { it.contentId })
        assertFalse(afterLibrary.agenda.days.single().episodes.single().isWatched)

        // 2. Adding a watch-progress row for a second series adds it to the agenda.
        allProgress.value = listOf(watchProgress(contentId = "tt2000002", name = "Spring"))
        advanceUntilIdle()
        val afterProgress = vm.uiState.value as CalendarUiState.Content
        assertEquals(
            setOf("tt1000001", "tt2000002"),
            afterProgress.agenda.days.single().episodes.mapTo(HashSet()) { it.contentId }
        )

        // 3. Emitting a watched item re-consults getWatchedShowEpisodes() and marks the episode watched.
        coEvery { watchProgressRepository.getWatchedShowEpisodes() } returns mapOf(
            "tt1000001" to setOf(1 to 1)
        )
        watchedItems.value = listOf(watchedItem(contentId = "tt1000001", title = "Sintel"))
        advanceUntilIdle()
        val afterWatched = vm.uiState.value as CalendarUiState.Content
        val sintelEpisode = afterWatched.agenda.days.single().episodes.first { it.contentId == "tt1000001" }
        assertTrue(sintelEpisode.isWatched)

        coVerify(exactly = 1) { calendarRepository.getOrRefresh(1) }
        coVerify(exactly = 3) { watchProgressRepository.getWatchedShowEpisodes() }
    }

    private fun scheduleOf(vararg entries: SimklCalendarEntry) {
        coEvery { calendarRepository.getOrRefresh(1) } returns
            CalendarLoadResult.Ready(snapshot = snapshotWith(*entries), fromCache = true, stale = false)
    }

    private fun shownIds(vm: CalendarViewModel): List<String> =
        (vm.uiState.value as CalendarUiState.Content).agenda.days.flatMap { day -> day.episodes.map { it.contentId } }

    private fun hiding(word: String) =
        ActiveFilter(ContentFilter(listOf(FilterPack("p", words = listOf(PackWord(word))))), preview = false)

    @Test
    fun `an age limit shows only series rated within it, unrated and failed lookups stay hidden`() = runTest(testDispatcher) {
        val ids = listOf("tt1000001", "tt1000002", "tt1000003")
        libraryItems.value = ids.map { librarySeries(id = it, name = it) }
        scheduleOf(*ids.map { sampleEntry(imdbId = it) }.toTypedArray())
        coEvery { activeRatingCap.current() } returns ContentRatingCap.STRICTEST
        every { metaRepository.getMetaFromAllAddons(any(), any()) } answers {
            when (secondArg<String>()) {
                "tt1000001" -> flowOf(NetworkResult.Success(meta("tt1000001", ageRating = "TV-Y")))
                "tt1000002" -> flowOf(NetworkResult.Success(meta("tt1000002", ageRating = "TV-MA")))
                else -> flowOf(NetworkResult.Error("down"))
            }
        }

        val vm = createViewModel()
        val seen = mutableListOf<CalendarUiState>()
        backgroundScope.launch { vm.uiState.collect { seen += it } }
        advanceTimeBy(5_000)

        assertEquals(listOf("tt1000001"), shownIds(vm))
        assertFalse(seen.filterIsInstance<CalendarUiState.Content>().any { state ->
            state.agenda.days.any { day -> day.episodes.any { it.contentId != "tt1000001" } }
        })
        vm.viewModelScope.cancel()
    }

    @Test
    fun `a title the filters start to hide leaves the open page without being shown again`() = runTest(testDispatcher) {
        libraryItems.value = listOf(librarySeries("tt1000001", "Sintel"), librarySeries("tt1000002", "Zombie Farm"))
        scheduleOf(sampleEntry(imdbId = "tt1000001"), sampleEntry(imdbId = "tt1000002"))

        val vm = createViewModel()
        advanceTimeBy(5_000)
        assertEquals(setOf("tt1000001", "tt1000002"), shownIds(vm).toSet())

        val seen = mutableListOf<CalendarUiState>()
        backgroundScope.launch { vm.uiState.drop(1).collect { seen += it } }
        runCurrent()
        coEvery { activeContentFilter.current() } returns hiding("zombie")
        filterChanges.tryEmit(Unit)
        runCurrent()
        assertEquals(CalendarUiState.Loading, vm.uiState.value)
        advanceTimeBy(5_000)

        assertEquals(listOf("tt1000001"), shownIds(vm))
        assertFalse(seen.filterIsInstance<CalendarUiState.Content>().any { state ->
            state.agenda.days.any { day -> day.episodes.any { it.contentId == "tt1000002" } }
        })
        coVerify(exactly = 1) { calendarRepository.getOrRefresh(1) }
        vm.viewModelScope.cancel()
    }

    @Test
    fun `a synced series with no stored name is judged by the title its card shows`() = runTest(testDispatcher) {
        watchedItems.value = listOf(watchedItem("tt1000001", ""), watchedItem("tt1000002", "Sintel"))
        scheduleOf(
            sampleEntry(imdbId = "tt1000001", showTitle = "Zombie Farm"),
            sampleEntry(imdbId = "tt1000002")
        )
        coEvery { activeContentFilter.current() } returns hiding("zombie")

        val vm = createViewModel()
        advanceTimeBy(5_000)

        assertEquals(listOf("tt1000002"), shownIds(vm))
        vm.viewModelScope.cancel()
    }

    @Test
    fun `a page with every series hidden stops loading and reads as nothing ahead`() = runTest(testDispatcher) {
        libraryItems.value = listOf(librarySeries("tt1000001", "Zombie Farm"))
        scheduleOf(sampleEntry(imdbId = "tt1000001"))
        coEvery { activeContentFilter.current() } returns hiding("zombie")

        val vm = createViewModel()
        advanceTimeBy(9_000)
        assertEquals(CalendarUiState.Loading, vm.uiState.value)
        advanceTimeBy(2_000)
        assertEquals(CalendarUiState.EmptyNothingAhead, vm.uiState.value)
        vm.viewModelScope.cancel()
    }

    @Test
    fun `limits that cannot be read show no titles`() = runTest(testDispatcher) {
        libraryItems.value = listOf(librarySeries("tt1000001", "Sintel"))
        scheduleOf(sampleEntry(imdbId = "tt1000001"))
        coEvery { activeContentFilter.current() } throws IOException("broken pack file")

        val vm = createViewModel()
        advanceUntilIdle()

        assertTrue(vm.uiState.value is CalendarUiState.Error)
    }

    @Test
    fun `coming back updates what has aired without Loading and refetches only a schedule past its 6 hours`() = runTest(testDispatcher) {
        libraryItems.value = listOf(librarySeries("tt1000001", "Sintel"))
        scheduleOf(sampleEntry(imdbId = "tt1000001"))
        val vm = createViewModel()
        vm.onResume() // The first open: the running load is enough.
        advanceUntilIdle()
        val seen = mutableListOf<CalendarUiState>()
        backgroundScope.launch { vm.uiState.collect { seen += it } }
        fun aired() = (vm.uiState.value as CalendarUiState.Content).agenda.days.single().episodes.single().isAired
        assertFalse(aired())
        coVerify(exactly = 1) { calendarRepository.getOrRefresh(1) }

        now = nowEpochMs + 60_000L
        vm.onResume()
        advanceUntilIdle()
        coVerify(exactly = 1) { calendarRepository.getOrRefresh(1) }

        now = Instant.parse("2026-12-05T22:00:00Z").toEpochMilli()
        coEvery { calendarRepository.getOrRefresh(1) } returns
            CalendarLoadResult.Error(cause = IOException("offline"), cachedSnapshot = null)
        vm.onResume()
        advanceUntilIdle()

        assertTrue(aired())
        coVerify(exactly = 2) { calendarRepository.getOrRefresh(1) }

        coEvery { calendarRepository.getOrRefresh(1) } returns CalendarLoadResult.Ready(
            snapshot = snapshotWith(sampleEntry(imdbId = "tt1000001"), sampleEntry(imdbId = "tt1000001", episode = 2)),
            fromCache = false,
            stale = false
        )
        vm.onResume()
        advanceUntilIdle()
        assertEquals(2, shownIds(vm).size)
        assertTrue(seen.all { it is CalendarUiState.Content })
    }

    private fun meta(id: String, ageRating: String): Meta = Meta(
        id = id, type = ContentType.SERIES, name = id, poster = null, posterShape = PosterShape.POSTER,
        background = null, logo = null, description = null, releaseInfo = null, imdbRating = null,
        genres = emptyList(), runtime = null, director = emptyList(), cast = emptyList(), videos = emptyList(),
        country = null, awards = null, language = null, links = emptyList(), ageRating = ageRating
    )

    @Test
    fun `the episode code is season and episode, or the number alone for anime`() {
        assertEquals("S2 E5", formatCalendarEpisodeCode(2, 5))
        assertEquals("E1224", formatCalendarEpisodeCode(null, 1224))
    }

    @Test
    fun `episode subtitle formatting handles aired, upcoming, timeless, and untitled entries`() {
        assertEquals(
            "21:00 \u00B7 The Proposal",
            formatCalendarEpisodeSubtitle(
                isAired = false,
                hasAirTime = true,
                airLocalTime = LocalTime.of(21, 0),
                episodeTitle = "The Proposal",
                airedTimeFormat = { "Aired $it" },
                airedOnlyLabel = "Aired"
            )
        )
        assertEquals(
            "Aired 21:00 \u00B7 The Long Night",
            formatCalendarEpisodeSubtitle(
                isAired = true,
                hasAirTime = true,
                airLocalTime = LocalTime.of(21, 0),
                episodeTitle = "The Long Night",
                airedTimeFormat = { "Aired $it" },
                airedOnlyLabel = "Aired"
            )
        )
        assertEquals(
            "The Breakup",
            formatCalendarEpisodeSubtitle(
                isAired = false,
                hasAirTime = false,
                airLocalTime = null,
                episodeTitle = "The Breakup",
                airedTimeFormat = { "Aired $it" },
                airedOnlyLabel = "Aired"
            )
        )
        assertEquals(
            "The Long Night",
            formatCalendarEpisodeSubtitle(
                isAired = true,
                hasAirTime = false,
                airLocalTime = null,
                episodeTitle = "The Long Night",
                airedTimeFormat = { "Aired $it" },
                airedOnlyLabel = "Aired"
            )
        )
        assertEquals(
            "21:00",
            formatCalendarEpisodeSubtitle(
                isAired = false,
                hasAirTime = true,
                airLocalTime = LocalTime.of(21, 0),
                episodeTitle = null,
                airedTimeFormat = { "Aired $it" },
                airedOnlyLabel = "Aired"
            )
        )
        assertEquals(
            "Aired 21:00",
            formatCalendarEpisodeSubtitle(
                isAired = true,
                hasAirTime = true,
                airLocalTime = LocalTime.of(21, 0),
                episodeTitle = null,
                airedTimeFormat = { "Aired $it" },
                airedOnlyLabel = "Aired"
            )
        )
        assertEquals(
            "Aired",
            formatCalendarEpisodeSubtitle(
                isAired = true,
                hasAirTime = false,
                airLocalTime = null,
                episodeTitle = null,
                airedTimeFormat = { "Aired $it" },
                airedOnlyLabel = "Aired"
            )
        )
        assertEquals(
            "",
            formatCalendarEpisodeSubtitle(
                isAired = false,
                hasAirTime = false,
                airLocalTime = null,
                episodeTitle = null,
                airedTimeFormat = { "Aired $it" },
                airedOnlyLabel = "Aired"
            )
        )
    }

    private fun snapshotWith(vararg entries: SimklCalendarEntry): CalendarCacheSnapshot =
        CalendarCacheSnapshot(
            fetchedAtEpochMs = nowEpochMs,
            horizonEndEpochMs = horizonEndEpochMs,
            entries = entries.toList(),
            parseVersion = SimklCalendarParser.PARSE_VERSION
        )

    private fun sampleEntry(
        imdbId: String = "tt1000001",
        showTitle: String = "Sintel",
        season: Int = 1,
        episode: Int = 1
    ): SimklCalendarEntry = SimklCalendarEntry(
        simklId = 101L,
        imdbId = imdbId,
        tmdbId = null,
        showTitle = showTitle,
        posterPath = null,
        fanartPath = null,
        season = season,
        episode = episode,
        episodeTitle = "The Proposal",
        airInstantEpochMs = Instant.parse("2026-12-05T21:00:00Z").toEpochMilli(),
        airDateIso = "2026-12-05",
        hasAirTime = true
    )

    private fun librarySeries(id: String, name: String): LibraryEntry = LibraryEntry(
        id = id,
        type = "series",
        name = name,
        poster = null,
        background = null,
        logo = null,
        description = null,
        releaseInfo = null,
        imdbRating = null,
        genres = emptyList(),
        addonBaseUrl = null,
        listedAt = 100L,
        trackerList = null
    )

    private fun watchProgress(contentId: String, name: String): WatchProgress = WatchProgress(
        contentId = contentId,
        contentType = "series",
        name = name,
        poster = null,
        backdrop = null,
        logo = null,
        videoId = "$contentId:1:1",
        season = 1,
        episode = 1,
        episodeTitle = "Ep 1",
        position = 100L,
        duration = 1000L,
        lastWatched = 200L
    )

    private fun watchedItem(contentId: String, title: String): WatchedItem = WatchedItem(
        contentId = contentId,
        contentType = "series",
        title = title,
        season = 1,
        episode = 1,
        watchedAt = 300L,
        poster = null,
        backdrop = null
    )
}
