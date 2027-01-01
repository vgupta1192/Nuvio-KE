package com.nuvio.tv.ui.screens.detail.artwork

import android.app.Application
import android.content.Context
import android.graphics.Color as AndroidColor
import android.os.Looper
import android.view.KeyEvent.KEYCODE_BACK
import android.view.KeyEvent.KEYCODE_DPAD_CENTER
import android.view.KeyEvent.KEYCODE_DPAD_DOWN
import android.view.KeyEvent.KEYCODE_DPAD_LEFT
import android.view.KeyEvent.KEYCODE_DPAD_RIGHT
import android.view.KeyEvent.KEYCODE_DPAD_UP
import android.view.KeyEvent.KEYCODE_MENU
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.core.view.children
import androidx.test.platform.app.InstrumentationRegistry
import coil3.SingletonImageLoader
import com.nuvio.tv.R
import com.nuvio.tv.core.artwork.ArtworkAnswer
import com.nuvio.tv.core.artwork.ArtworkImage
import com.nuvio.tv.core.artwork.ArtworkPickState
import com.nuvio.tv.core.artwork.ArtworkPicks
import com.nuvio.tv.core.artwork.ArtworkRequest
import com.nuvio.tv.core.artwork.ArtworkSourceList
import com.nuvio.tv.core.artwork.ArtworkSources
import com.nuvio.tv.core.contentfilter.TitleKind
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.server.PendingPhoto
import com.nuvio.tv.core.server.PhotoUploadServer
import com.nuvio.tv.data.local.ArtworkPickStore
import com.nuvio.tv.data.local.MyPhoto
import com.nuvio.tv.data.local.MyPhotoAddResult
import com.nuvio.tv.data.local.MyPhotoKind
import com.nuvio.tv.data.local.MyPhotosStore
import com.nuvio.tv.domain.artwork.ArtworkLanguage
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkSource
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.MadeArtwork
import com.nuvio.tv.domain.artwork.MadePoster
import com.nuvio.tv.domain.artwork.PickedTitle
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.PosterTitle
import com.nuvio.tv.domain.model.UserProfile
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.artwork.pictureLoader
import com.nuvio.tv.ui.screens.profile.PhotoUploadStart
import com.nuvio.tv.ui.screens.profile.PhotoUploadStarter
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import java.time.Duration
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Spec 212 C21 to C23: the maker's Photos tab, the phone's cards and the removal question, with real focus and keys. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class PosterMakerPhotosOnScreenTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var screen: ScreenHarness
    private val dir by lazy { File(folder.root, "my_photos") }
    /** Runs at once, or once [disk] is let go: what happens during a write. */
    private val disk = object : CoroutineDispatcher() {
        private var held: MutableList<Runnable>? = null
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            held?.add(block) ?: block.run()
        }
        fun hold() { held = mutableListOf() }
        fun letGo() {
            val blocks = held.orEmpty()
            held = null
            blocks.forEach { it.run() }
            screen.settle()
        }
    }
    private var addedAt: Instant = Clock.System.now()
    private val photos by lazy {
        MyPhotosStore(dir, object : Clock { override fun now() = addedAt }, disk)
    }
    private val sources = mockk<ArtworkSources> {
        coEvery { sourcesFor(any()) } returns ArtworkSourceList(listOf(ArtworkSource.TMDB), needsTmdbKey = false)
        coEvery { ask(any(), any()) } returns ArtworkAnswer(
            mapOf(ArtworkType.BACKDROP to listOf(ArtworkImage(ArtworkPick.tmdb("/backdrop.jpg", null)!!, ArtworkLanguage.NoText, 3840, 2160)))
        )
    }
    private val server = mockk<PhotoUploadServer>(relaxed = true)
    private val starts = mutableListOf<Set<MyPhotoKind>>()
    private var startResult: PhotoUploadStart = PhotoUploadStart.Started(server, URL)
    private lateinit var send: (PhotoUploadServer, PendingPhoto) -> Unit
    private val starter = mockk<PhotoUploadStarter> {
        every { start(any(), any(), any()) } answers {
            send = secondArg()
            starts += thirdArg<Set<MyPhotoKind>>()
            startResult
        }
    }
    private val people = MutableStateFlow<List<UserProfile>?>(listOf("Arshad", "Kamal", "Sara").mapIndexed { i, name -> UserProfile(i + 1, name, "#1E88E5") })
    /** By profile; null = cannot be read. */
    private val stored = mutableMapOf<Int, List<PickedTitle>?>()
    private val store = mockk<ArtworkPickStore> {
        every { titlesFor(any()) } answers {
            val id = firstArg<Int>()
            if (id in stored && stored[id] == null) flow { throw IOException("unreadable") } else flowOf(stored[id].orEmpty())
        }
    }
    private lateinit var maker: PosterMakerViewModel
    private var pageFocused = false

    @Before
    fun setUp() {
        SingletonImageLoader.setUnsafe(
            pictureLoader(InstrumentationRegistry.getInstrumentation().targetContext, sizeOf = { if ("photo://poster" in it) 800 to 1200 else if ("photo://landscape" in it) 1280 to 720 else 1600 to 900 }) { AndroidColor.GREEN }
        )
    }

    @After
    fun tearDown() {
        SingletonImageLoader.reset()
        clearMocks(sources, store, starter, server)
    }

    /** The maker over a page; the harness shows one screen, so each language gets its own. */
    private fun onMaker(
        type: ArtworkType = ArtworkType.POSTER,
        saved: MadePoster? = null,
        locale: String = "en",
        check: (Context) -> Unit
    ) {
        RuntimeEnvironment.setQualifiers("$locale-$SCREEN_QUALIFIERS")
        screen = ScreenHarness()
        screen.apply(object : Statement() {
            override fun evaluate() {
                maker = PosterMakerViewModel(sources, store, photos, starter, mockk<ProfileManager> { every { storedProfiles } returns people })
                maker.open(
                    PosterMakerTarget(
                        type, "Sintel", 1, ArtworkRequest(TitleKind.MOVIE, "tt1", null, emptyMap(), emptyMap(), "en"),
                        PagePictures(emptyMap(), emptyMap(), backdropFromAddon = true), ownPoster = null, saved = saved
                    )
                )
                screen.show {
                    val page = remember { FocusRequester() }
                    LaunchedEffect(Unit) { page.requestFocus() }
                    val state by maker.state.collectAsState()
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.size(50.dp).focusRequester(page).onFocusChanged { pageFocused = it.isFocused }.focusable())
                        state?.let {
                            PosterMaker(maker, it, PosterMakerTitle(setOf("tt1"), hasUnseen = false, deleteShowsAutomatic = false), null, null) { Color.White }
                        }
                    }
                }
                check(windowOf(first = true).context)
                maker.close()
                screen.settle()
            }
        }, Description.EMPTY).evaluate()
    }

    private val now get() = maker.state.value!!
    private fun ok() = screen.press(KEYCODE_DPAD_CENTER)
    private fun hold() = screen.hold(KEYCODE_DPAD_CENTER, repeats = 15)

    private fun addPhoto(kind: MyPhotoKind = MyPhotoKind.Poster, daysAgo: Int = 0): MyPhoto = runBlocking {
        addedAt = Clock.System.now() - daysAgo.days
        (photos.add(kind, byteArrayOf(1)) as MyPhotoAddResult.Added).photo
    }

    /** Newest first, as they are listed. */
    private fun twelve() = (11 downTo 0).map { addPhoto(daysAgo = it) }.reversed()

    private fun photoOf(photo: MyPhoto) = PosterImage.photo(photo.id)!!
    private fun recipe(photo: MyPhoto, type: ArtworkType = ArtworkType.POSTER) = openingPoster(type, photoOf(photo), PosterTitle.Text)
    private fun madeOn(photo: MyPhoto, key: String = "tt9", inUse: Boolean = true) =
        PickedTitle(setOf(key), emptyMap(), mapOf(ArtworkType.POSTER to MadeArtwork(recipe(photo), inUse, 1)))

    /** Opens the tab from the list: Image, then up to the tabs and along them. */
    private fun openPhotos() {
        ok()
        screen.press(KEYCODE_DPAD_UP, times = 2)
        screen.press(KEYCODE_DPAD_RIGHT, times = 3)
        assertEquals(PosterImageTab.PHOTOS, now.tab)
        screen.press(KEYCODE_DPAD_DOWN)
    }

    private fun sendPhoto(kind: MyPhotoKind = starts.last().single(), id: String = "p") {
        send(server, PendingPhoto(id, kind, byteArrayOf(1)))
        screen.settle()
    }

    @Test
    fun `a photo from the phone becomes the background with one OK, and the focus is on Image`() = onMaker {
        openPhotos()
        assertTrue(screen.shows("Every profile on this TV can use them. Backups include them."))
        ok()
        assertEquals(listOf(setOf(MyPhotoKind.Poster)), starts)
        assertTrue(screen.shows(URL))
        assertTrue(screen.shows("Confirm it here: it becomes the background"))
        sendPhoto()
        assertTrue(screen.shows("It is kept on this TV, where every profile can use it."))
        assertFalse(screen.shows(URL))
        assertTrue(photos.posterPhotos.value!!.isEmpty())
        ok()
        val photo = photos.posterPhotos.value!!.single()
        assertEquals(photoOf(photo), now.draft!!.image)
        assertEquals(PosterMakerPage.LIST, now.page)
        assertFalse(screen.shows(URL))
        assertNotNull(screen.boundsOf("Photo"))
        assertTrue(now.canSave)
        // It opens again where the photo is.
        ok()
        assertEquals(PosterImageTab.PHOTOS, now.tab)
        assertNotNull(screen.boundsOf("1 of 12 photos · Hold OK on one to remove it"))
        assertNotNull(screen.boundsOf("Today"))
        hold()
        assertEquals(photo, now.removal?.photo)
        assertFalse(pageFocused)
    }

    @Test
    fun `Discard keeps nothing and leaves the code there, Back closes it, and OK opens a new one`() = onMaker {
        openPhotos()
        ok()
        sendPhoto()
        screen.press(KEYCODE_DPAD_RIGHT)
        ok()
        assertTrue(screen.shows(URL))
        assertFalse(screen.shows("Use photo"))
        screen.press(KEYCODE_BACK)
        assertFalse(screen.shows(URL))
        assertEquals(PosterMakerPage.IMAGE, now.page)
        assertNull(now.photoNotice)
        assertTrue(photos.posterPhotos.value!!.isEmpty())
        ok()
        assertEquals(2, starts.size)
        assertFalse(pageFocused)
    }

    @Test
    fun `OK says why the code does not open`() {
        for ((result, text) in listOf(
            PhotoUploadStart.NoNetwork to "Connect to Wi-Fi or Ethernet to use this feature",
            PhotoUploadStart.NoPort to "Could not start server. All ports in use."
        )) onMaker {
            startResult = result
            openPhotos()
            ok()
            assertNotNull(screen.boundsOf(text))
            // The next thing done there takes it away.
            startResult = PhotoUploadStart.Started(server, URL)
            ok()
            assertNull(screen.boundsOf(text))
        }
    }

    @Test
    fun `with twelve the code does not open, and removing one makes room`() {
        val all = twelve()
        onMaker {
            openPhotos()
            ok()
            assertTrue(starts.isEmpty())
            assertNotNull(screen.boundsOf("12 of 12 photos. Hold OK on one to remove it first."))
            screen.press(KEYCODE_DPAD_RIGHT)
            hold()
            screen.press(KEYCODE_DPAD_RIGHT)
            ok()
            assertEquals(all.drop(1), photos.posterPhotos.value)
            assertNotNull(screen.boundsOf("11 of 12 photos · Hold OK on one to remove it"))
            // The focus is on the photo that took its place.
            hold()
            assertEquals(all[1], now.removal?.photo)
        }
    }

    @Test
    fun `removing the last one, alone on its line, takes the focus to the one before it`() {
        val all = twelve()
        onMaker {
            openPhotos()
            screen.press(KEYCODE_DPAD_DOWN, times = 4)
            hold()
            assertEquals(all.last(), now.removal?.photo)
            screen.press(KEYCODE_DPAD_RIGHT)
            ok()
            hold()
            assertEquals(all[10], now.removal?.photo)
            assertFalse(pageFocused)
        }
    }

    @Test
    fun `after ten minutes the card closes and the tab says so`() = onMaker {
        openPhotos()
        ok()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(10))
        screen.settle()
        assertFalse(screen.shows(URL))
        assertNotNull(screen.boundsOf("The code closed after 10 minutes. OK opens a new one."))
        ok()
        assertTrue(screen.shows(URL))
    }

    @Test
    fun `a photo that cannot be stored leaves the card open, and is said on the tab once the card is gone`() = onMaker {
        photos
        dir.writeText("no folder")
        openPhotos()
        ok()
        sendPhoto(id = "first")
        ok()
        assertTrue(screen.shows("Couldn't save it. Send it again from your phone, or press Back."))
        assertEquals(PosterMakerPage.IMAGE, now.page)
        sendPhoto(id = "second")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(10))
        screen.settle()
        assertTrue(screen.shows("Use photo"))
        ok()
        assertNotNull(screen.boundsOf("Couldn't save the photo. Try again."))
    }

    @Test
    fun `while a photo is stored neither card shows, and Back then does not hide that it failed`() = onMaker {
        photos
        dir.writeText("no folder")
        openPhotos()
        ok()
        sendPhoto()
        disk.hold()
        ok()
        assertFalse(screen.shows(URL))
        assertFalse(screen.shows("Use photo"))
        screen.press(KEYCODE_BACK)
        disk.letGo()
        assertFalse(screen.shows(URL))
        assertEquals(PosterMakerPage.IMAGE, now.page)
        assertNotNull(screen.boundsOf("Couldn't save the photo. Try again."))
    }

    @Test
    fun `a photo stored after its maker closed stays in the tab and touches no other poster`() = onMaker {
        openPhotos()
        ok()
        sendPhoto()
        disk.hold()
        ok()
        val target = now.target
        maker.close()
        maker.open(target)
        screen.settle()
        val before = now.draft
        disk.letGo()
        assertEquals(1, now.photos!!.size)
        assertEquals(before, now.draft)
        assertEquals(PosterMakerPage.LIST, now.page)
    }

    @Test
    fun `MENU asks too, no key does anything while the photo goes, and one that stays is said`() {
        val photo = addPhoto()
        onMaker {
            openPhotos()
            screen.press(KEYCODE_DPAD_RIGHT)
            screen.press(KEYCODE_MENU)
            assertEquals(photo, now.removal?.photo)
            // Its file cannot be deleted.
            photo.file.delete()
            File(photo.file, "x").mkdirs()
            screen.press(KEYCODE_DPAD_RIGHT)
            disk.hold()
            ok()
            assertTrue(now.saving)
            screen.press(KEYCODE_BACK)
            ok()
            assertEquals(PosterMakerQuestion.REMOVE_PHOTO, now.question)
            disk.letGo()
            assertNull(now.question)
            assertFalse(now.saving)
            assertNotNull(screen.boundsOf("Couldn't remove the photo. Try again."))
            // Still on it.
            hold()
            assertEquals(photo, now.removal?.photo)
        }
    }

    @Test
    fun `before there is a poster, a photo removed again is named as gone`() {
        val photo = addPhoto()
        coEvery { sources.ask(any(), any()) } coAnswers { awaitCancellation() }
        onMaker {
            maker.showPage(PosterMakerPage.IMAGE)
            maker.take(PosterPart.Image(photoOf(photo)))
            runBlocking { photos.remove(photo.id) }
            screen.settle()
            assertNull(now.draft)
            assertNotNull(screen.boundsOf("This photo is not on this TV."))
        }
    }

    @Test
    fun `the question names the poster being made, whose others use it, and a doubt, and only what applies`() {
        val photo = addPhoto(daysAgo = 400)
        val other = addPhoto(daysAgo = 401)
        fun body(titles: Map<Int, List<PickedTitle>?>, inDraft: Boolean): String {
            stored.clear()
            stored.putAll(titles)
            var text = ""
            onMaker(saved = recipe(if (inDraft) photo else other)) { context ->
                ok()
                if (!inDraft) screen.press(KEYCODE_DPAD_UP)
                screen.settle()
                maker.askToRemove(photo, setOf("tt1"))
                screen.settle()
                text = texts().first { it.startsWith("Added") }.substringAfter(". ")
            }
            return text
        }
        val end = "This cannot be undone."
        assertEquals("No poster uses it. $end", body(emptyMap(), inDraft = false))
        // Its own saved form is the poster being made; one not in use counts like any other.
        assertEquals("The poster you are making will need another image. $end", body(mapOf(1 to listOf(madeOn(photo, "tt1"))), inDraft = true))
        assertEquals(
            "The poster you are making and those of Kamal and Sara will need another image. $end",
            body(mapOf(2 to listOf(madeOn(photo)), 3 to listOf(madeOn(photo, inUse = false))), inDraft = true)
        )
        assertEquals("The posters of Arshad will need another image. $end", body(mapOf(1 to listOf(madeOn(photo, "tt1"))), inDraft = false))
        assertEquals(
            "The posters of Sara will need another image. Could not check every profile. $end",
            body(mapOf(2 to null, 3 to listOf(madeOn(photo))), inDraft = false)
        )
        assertEquals("Could not check every profile. $end", body(mapOf(2 to null), inDraft = false))
        people.value = null
        assertEquals("Could not check every profile. $end", body(emptyMap(), inDraft = false))
    }

    @Test
    fun `without its photo the poster being made shows none and cannot be saved`() {
        val photo = addPhoto()
        onMaker(saved = recipe(photo)) {
            assertEquals(AndroidColor.GREEN, screen.pixel(196, 100))
            ok()
            hold()
            assertTrue(screen.shows("REMOVE THIS PHOTO?"))
            // Cancel has the focus.
            ok()
            assertNull(now.question)
            assertEquals(1, photos.posterPhotos.value!!.size)
            hold()
            screen.press(KEYCODE_DPAD_RIGHT)
            ok()
            assertTrue(photos.posterPhotos.value!!.isEmpty())
            assertFalse(AndroidColor.GREEN == screen.pixel(196, 100))
            // On Add from phone, the only tile.
            ok()
            assertTrue(screen.shows(URL))
            screen.press(KEYCODE_BACK)
            screen.press(KEYCODE_BACK)
            assertNotNull(screen.boundsOf("This photo is not on this TV."))
            assertNotNull(screen.boundsOf("Pick another"))
            assertFalse(now.canSave)
            assertFalse(pageFocused)
        }
    }

    @Test
    fun `Delete says that the photo stays, while it is there`() {
        val photo = addPhoto()
        onMaker(saved = recipe(photo)) {
            maker.ask(PosterMakerQuestion.DELETE)
            screen.settle()
            assertTrue(screen.shows("This cannot be undone. The photo stays in Photos."))
        }
        runBlocking { photos.remove(photo.id) }
        onMaker(saved = recipe(photo)) {
            maker.ask(PosterMakerQuestion.DELETE)
            screen.settle()
            assertTrue(screen.shows("This cannot be undone."))
        }
    }

    @Test
    fun `a photo of the shape being made cannot be moved until it is zoomed, one of the other shape can`() {
        val upright = addPhoto()
        val wide = addPhoto(MyPhotoKind.Landscape)
        for ((type, photo, moves) in listOf(
            Triple(ArtworkType.POSTER, upright, false), Triple(ArtworkType.LANDSCAPE, wide, false),
            Triple(ArtworkType.POSTER, wide, true), Triple(ArtworkType.LANDSCAPE, upright, true)
        )) onMaker(type, saved = recipe(photo, type)) {
            // Below Zoom is Move the image, or Logo when that is off.
            screen.press(KEYCODE_DPAD_DOWN, times = 2)
            ok()
            assertEquals("$type ${photo.kind}", if (moves) PosterMakerPage.MOVING_IMAGE else PosterMakerPage.LOGO, now.page)
            if (moves) return@onMaker
            screen.press(KEYCODE_BACK)
            maker.change { it.zoomed(1) }
            screen.settle()
            screen.press(KEYCODE_DPAD_UP, times = 3)
            screen.press(KEYCODE_DPAD_DOWN, times = 2)
            ok()
            assertEquals("$type ${photo.kind}, zoomed", PosterMakerPage.MOVING_IMAGE, now.page)
        }
    }

    @Test
    fun `a landscape image has both shapes in lines of two, and asks the phone for a wide one`() {
        val wide = addPhoto(MyPhotoKind.Landscape, daysAgo = 2)
        val upright = addPhoto(daysAgo = 1)
        onMaker(ArtworkType.LANDSCAPE) {
            openPhotos()
            screen.press(KEYCODE_DPAD_RIGHT)
            screen.settle()
            assertEquals(photoOf(upright), now.shown!!.image)
            screen.press(KEYCODE_DPAD_DOWN)
            ok()
            assertEquals(photoOf(wide), now.draft!!.image)
            ok()
            screen.press(KEYCODE_DPAD_UP)
            ok()
            assertEquals(setOf(MyPhotoKind.Landscape), starts.single())
        }
    }

    @Test
    fun `a photo removed while the list of photos is not read yet does not look gone`() {
        val state = PosterMakerState(
            PosterMakerTarget(
                ArtworkType.POSTER, "Sintel", 1, ArtworkRequest(TitleKind.MOVIE, "tt1", null, emptyMap(), emptyMap(), "en"),
                PagePictures(emptyMap(), emptyMap(), backdropFromAddon = true), ownPoster = null, saved = null
            ),
            PosterOffers(PagePictures(emptyMap(), emptyMap(), backdropFromAddon = true), emptyList(), "en")
        )
        val photo = photoOf(addPhoto())
        assertFalse(state.isBroken(photo))
        assertTrue(state.copy(photos = emptyList()).isBroken(photo))
        assertFalse(state.copy(photos = photos.posterPhotos.value).isBroken(photo))
    }

    @Test
    fun `in every language the tabs, the line, both cards and the question show whole`() {
        repeat(2) { addPhoto(daysAgo = 30 + it) }
        val photo = photos.posterPhotos.value!!.first()
        val long = "A rather long name"
        people.value = List(5) { UserProfile(it + 1, "$long $it", "#1E88E5") }
        repeat(4) { stored[it + 1] = listOf(madeOn(photo)) }
        stored[5] = null
        val cut = ArrayList<String>()
        for (locale in locales()) onMaker(saved = recipe(photo), locale = locale) { context ->
            fun check(what: String, vararg texts: String) = texts.forEach { text ->
                val node = nodes().find { node -> node.texts().any { it == text } }
                val isWhole = node != null && node.boundsInRoot.height >= node.size.height - 1 && node.boundsInRoot.width >= node.size.width - 1 &&
                    node.boundsInRoot.top >= 0 && node.boundsInRoot.bottom <= 540
                if (!isWhole) cut += "$locale $what: $text ${node?.boundsInRoot} of ${node?.size}"
            }
            ok()
            screen.settle()
            val tabs = listOf(
                R.string.poster_maker_tab_backdrops, R.string.poster_maker_tab_posters, R.string.poster_maker_tab_colours, R.string.poster_maker_tab_photos
            ).map(context::getString)
            check("tab", tabs.last())
            val rtl = context.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
            // Opens with the last one in view, and each comes into view with its pill as the focus goes along them.
            screen.press(KEYCODE_DPAD_UP)
            val (back, on) = if (rtl) KEYCODE_DPAD_RIGHT to KEYCODE_DPAD_LEFT else KEYCODE_DPAD_LEFT to KEYCODE_DPAD_RIGHT
            fun checkTab(tab: Int) {
                assertEquals("$locale", tab, now.tab.ordinal)
                check("tab", tabs[tab])
                val bounds = screen.boundsOf(tabs[tab])
                val panel = if (rtl) 40f..416f else 544f..920f
                if (bounds == null || bounds.left - 14 !in panel || bounds.right + 14 !in panel) cut += "$locale tab ${tabs[tab]} at $bounds"
            }
            for (tab in 2 downTo 0) {
                screen.press(back)
                checkTab(tab)
            }
            for (tab in 1..3) {
                screen.press(on)
                checkTab(tab)
            }
            screen.press(KEYCODE_DPAD_DOWN)
            nodes().first { node -> node.texts().any { it == context.getString(R.string.profile_add_from_phone) } }.let { label ->
                val laidOut = mutableListOf<TextLayoutResult>()
                label.config[SemanticsActions.GetTextLayoutResult].action!!(laidOut)
                if (laidOut.single().hasVisualOverflow) cut += "$locale label: ${label.texts()}"
            }
            for (notice in PosterPhotoNotice.entries + null) {
                maker.sayOfPhotos(notice)
                screen.settle()
                val text = texts().last { it in lineTexts(context) }
                check("line", text)
            }
            maker.askToRemove(photo, setOf("tt1"))
            screen.settle()
            check("question", texts().first { long in it }, context.getString(R.string.action_cancel))
            screen.press(KEYCODE_BACK)
            maker.addFromPhone()
            screen.settle()
            check("code", context.getString(R.string.photo_upload_title), URL, context.getString(R.string.photo_upload_waiting))
            sendPhoto()
            check("confirm", context.getString(R.string.poster_maker_photo_confirm_body), context.getString(R.string.poster_maker_photo_use))
            check("confirm", context.getString(R.string.photo_upload_confirm_discard))
        }
        assertTrue(cut.joinToString("\n"), cut.isEmpty())
    }

    private fun lineTexts(context: Context) = listOf(
        context.getString(R.string.poster_maker_photos_count, 2, 12), context.getString(R.string.poster_maker_photos_full, 2, 12),
        context.getString(R.string.error_network_required), context.getString(R.string.error_server_ports_unavailable),
        context.getString(R.string.poster_maker_photos_closed), context.getString(R.string.photo_upload_failed), context.getString(R.string.my_photo_remove_failed)
    )

    private fun locales(): List<String> {
        val translated = File("src/main/res").list().orEmpty()
            .filter { it.startsWith("values-") && File("src/main/res/$it/strings.xml").exists() }
            .map { it.removePrefix("values-") }
        assertTrue("$translated", translated.size >= 45)
        return listOf("en") + translated.sorted()
    }

    private fun windowOf(first: Boolean): View = WindowInspector.getGlobalWindowViews().let { if (first) it.first() else it.last() }

    /** Of the window on top. */
    private fun nodes(): List<SemanticsNode> =
        windowOf(first = false).composeRoot()!!.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)

    private fun SemanticsNode.texts(): List<String> = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
    private fun texts(): List<String> = nodes().flatMap { it.texts() }

    private fun View.composeRoot(): RootForTest? =
        this as? RootForTest ?: (this as? ViewGroup)?.children?.firstNotNullOfOrNull { it.composeRoot() }

    private companion object {
        /** As long as a real one. */
        const val URL = "http://192.168.100.119:8110/u/4f0c9a1be27d63580a41d9e2c7b6f315/"
    }
}
