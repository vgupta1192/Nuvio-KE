package com.nuvio.tv.ui.screens.player

import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.server.DeviceIpAddress
import com.nuvio.tv.core.server.SubtitleFileServer
import com.nuvio.tv.core.server.SubtitleFileWebPage
import com.nuvio.tv.data.local.PhoneSubtitleAddResult
import com.nuvio.tv.data.local.PhoneSubtitleStore
import com.nuvio.tv.domain.model.Subtitle
import com.nuvio.tv.ui.components.PanelActionRow
import com.nuvio.tv.ui.components.marquee.rememberQrCode
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.theme.NuvioTheme
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** The film or episode a sent file is for: [id] files it, the rest names it on the phone. */
internal data class PhoneSubtitleVideo(val id: String, val title: String, val season: Int?, val episode: Int?)

internal typealias AddPhoneSubtitle = suspend (fileName: String, bytes: ByteArray) -> PhoneSubtitleAddResult

/** A running subtitle page and its QR address. */
internal class StartedSubtitleServer(val server: SubtitleFileServer, val url: String)

/** Starts the phone's subtitle page on this TV's LAN address; null with no network or no free port. */
class SubtitleFileServerStarter @Inject constructor(@ApplicationContext private val context: Context) {
    internal fun start(video: PhoneSubtitleVideo, add: AddPhoneSubtitle): StartedSubtitleServer? {
        val ip = DeviceIpAddress.get(context) ?: return null
        val server = SubtitleFileServer.startOnAvailablePort(
            pageHtml = { SubtitleFileWebPage.html(context, video.title, video.season, video.episode) },
            addFile = add
        ) ?: return null
        return StartedSubtitleServer(server, server.url(ip))
    }
}

/**
 * The Subtitles panel's Send from your phone page (Spec 222 X3-09) and its server, which runs only while the page is
 * open on screen. Main thread, except the phone's sends. [add] stores a file for a video; [arrived] gets each stored one.
 */
internal class PhoneSubtitlePage(
    private val scope: CoroutineScope,
    private val video: () -> PhoneSubtitleVideo,
    private val startServer: (PhoneSubtitleVideo, AddPhoneSubtitle) -> StartedSubtitleServer?,
    private val add: suspend (videoId: String, fileName: String, bytes: ByteArray) -> PhoneSubtitleAddResult,
    private val arrived: (videoId: String, Subtitle) -> Unit
) {
    private val _open = MutableStateFlow(false)
    val open: StateFlow<Boolean> = _open.asStateFlow()

    /** The address to scan; null with no network. */
    private val _url = MutableStateFlow<String?>(null)
    val url: StateFlow<String?> = _url.asStateFlow()

    private var server: SubtitleFileServer? = null
    /** Closed pages whose phone may still be reading its answer. */
    private val closing = mutableSetOf<SubtitleFileServer>()

    fun open() {
        _open.value = true
        start()
    }

    /** Back, a stored file, or the Subtitles panel closing. */
    fun close() {
        _open.value = false
        stop()
    }

    /** Also when the app comes back to the open page: with a new address. */
    fun start() {
        if (server != null || !_open.value) return
        val target = video()
        val started = startServer(target) { name, bytes ->
            add(target.id, name, bytes).also { result ->
                if (result is PhoneSubtitleAddResult.Added) scope.launch { onStored(target.id, result.subtitle) }
            }
        } ?: return
        server = started.server
        _url.value = started.url
    }

    /** The phone reads "closed" from now on; the server goes a moment later, after the answer still on its way. */
    fun stop() {
        val stopping = server ?: return
        server = null
        _url.value = null
        stopping.expire()
        closing += stopping
        scope.launch {
            delay(ANSWER_GRACE)
            if (closing.remove(stopping)) stopping.stop()
        }
    }

    /** The player is going. */
    fun release() {
        stop()
        closing.forEach { it.stop() }
        closing.clear()
    }

    /** Picked even if Back closed the page while the TV was checking the file: the phone says it is showing. */
    private fun onStored(videoId: String, subtitle: Subtitle) {
        arrived(videoId, subtitle)
        close()
    }

    companion object {
        val ANSWER_GRACE: Duration = 3.seconds
    }
}

/** Ends [page] with the panel it is in ([panelShown]), and its server while the app is not on screen. */
@Composable
internal fun PhoneSubtitlePageLifecycle(page: PhoneSubtitlePage, panelShown: Boolean) {
    val open by page.open.collectAsState()
    LaunchedEffect(panelShown) { if (!panelShown) page.close() }
    if (open) {
        LifecycleStartEffect(page) {
            page.start()
            onStopOrDispose { page.stop() }
        }
    }
}

private val QrSize = 116.dp
private const val QR_FILL = 0.86f

/** Stage phone-scan: the code beside what to do, the address, Back to tracks. [url] null = no network: only the Wi-Fi line. */
@Composable
internal fun PhoneSubtitleScanPage(url: String?, backFocusRequester: FocusRequester, onBack: () -> Unit) {
    val marquee = NuvioTheme.marquee
    val note = MaterialTheme.typography.bodySmall.copy(lineHeight = 17.sp, letterSpacing = 0.sp)
    // The button that opened the page left with the focus, and Android hands it on within that frame, before this row
    // listens: it would be focused without its ring. Then it waits for the panel's own request.
    var listening by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        withFrameNanos {}
        listening = true
    }
    Column(modifier = Modifier.keepScreenOn()) {
        if (url == null) {
            Text(
                text = stringResource(R.string.photo_upload_wifi),
                style = note,
                color = marquee.onImage2,
                modifier = Modifier.padding(start = 10.dp, end = 10.dp, top = 4.dp, bottom = 14.dp)
            )
        } else {
            val qr = rememberQrCode(url)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.padding(start = 10.dp, end = 10.dp, top = 4.dp, bottom = 8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(QrSize)
                        .clip(RoundedCornerShape(10.dp))
                        .background(NuvioPrimitives.white),
                    contentAlignment = Alignment.Center
                ) {
                    qr?.let {
                        Image(
                            bitmap = it,
                            contentDescription = stringResource(R.string.cd_qr_code),
                            modifier = Modifier.size(QrSize * QR_FILL)
                        )
                    }
                }
                Column {
                    Text(
                        text = stringResource(R.string.sub_phone_scan_title),
                        style = NuvioTheme.textStyles.meta.copy(
                            fontSize = 14.sp,
                            lineHeight = 19.sp,
                            fontWeight = FontWeight.SemiBold
                        ),
                        color = NuvioPrimitives.white
                    )
                    Text(
                        text = stringResource(R.string.sub_phone_scan_body, PhoneSubtitleStore.MAX_BYTES / (1024 * 1024)),
                        style = note,
                        color = marquee.onImage2,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }
            Text(
                text = url,
                style = NuvioTheme.textStyles.caption.copy(
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    fontWeight = FontWeight.SemiBold
                ),
                color = NuvioPrimitives.white.copy(alpha = 0.85f),
                modifier = Modifier.padding(start = 10.dp, end = 10.dp, top = 2.dp, bottom = 12.dp)
            )
        }
        PanelActionRow(
            label = stringResource(R.string.panel_back_to_tracks),
            icon = Icons.AutoMirrored.Filled.ArrowBack,
            onClick = onBack,
            modifier = Modifier.focusProperties { canFocus = listening },
            focusRequester = backFocusRequester
        )
    }
}
