package com.nuvio.tv.core.server

import android.content.Context
import com.nuvio.tv.R
import com.nuvio.tv.core.util.withAppLocale
import com.nuvio.tv.data.local.PhoneSubtitleStore

/**
 * The phone page of [SubtitleFileServer] (Spec 222, sandbox spec-222-player-extras stage phone-page):
 * choose a file, send it raw, read what the TV made of it. The page refuses a wrong ending or a file
 * over the cap before sending; the TV checks again. Inline only. Every text is an app string in the
 * app's language, set through textContent from one escaped JS object; the title being watched (an
 * addon's text), the file name and the TV's answer are never parsed as HTML.
 */
object SubtitleFileWebPage {
    /** [season] and [episode] are null for a film. */
    fun html(appContext: Context, title: String, season: Int?, episode: Int?): String {
        val context = appContext.withAppLocale()
        fun text(id: Int): String = context.getString(id).jsEscaped()
        val maxMb = PhoneSubtitleStore.MAX_BYTES / (1024 * 1024)
        val isEpisode = season != null && episode != null
        val episodeCode = if (isEpisode) context.getString(R.string.season_episode_format, season, episode) else ""
        val limits = if (isEpisode) R.string.web_sub_for_episode else R.string.web_sub_for_film
        return """
<!DOCTYPE html>
<html ${context.htmlLangDir()}>
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="referrer" content="no-referrer">
<title></title>
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; -webkit-tap-highlight-color: transparent; }
  [hidden] { display: none !important; }
  html, body { background: #000; color: #fff; min-height: 100%; }
  body { font-family: Inter, -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif; }
  .pg { max-width: 480px; min-height: 100vh; min-height: 100dvh; margin: 0 auto; padding: 20px 18px 24px; display: flex; flex-direction: column; gap: 14px; }
  .brand { font-size: 15px; line-height: 20px; font-weight: 700; color: #fff; }
  section { flex: 1; display: flex; flex-direction: column; gap: 14px; }
  h1 { font-size: 26px; line-height: 32px; font-weight: 700; letter-spacing: -0.3px; overflow-wrap: anywhere; }
  .sub { font-size: 14px; line-height: 19px; color: rgba(255,255,255,.5); overflow-wrap: anywhere; }
  .sub b { color: rgba(255,255,255,.78); font-weight: 600; unicode-bidi: isolate; }
  .drop { flex: 1; min-height: 220px; border-radius: 20px; box-shadow: inset 0 0 0 1.5px rgba(255,255,255,.22); background: rgba(255,255,255,.04); display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 10px; text-align: center; padding: 0 20px; cursor: pointer; }
  .drop svg { width: 44px; height: 44px; fill: #fff; }
  .drop b { font-size: 18px; line-height: 24px; }
  .drop span { font-size: 14px; line-height: 19px; color: rgba(255,255,255,.5); }
  .drop input { position: absolute; width: 1px; height: 1px; opacity: 0; }
  .file { display: flex; align-items: center; gap: 12px; border-radius: 16px; background: rgba(255,255,255,.08); box-shadow: inset 0 0 0 1.5px #fff; padding: 12px 14px; }
  .file i { flex: none; width: 36px; height: 44px; border-radius: 7px; background: #9EC3D8; color: #000; font: 800 11px/44px Inter, sans-serif; font-style: normal; text-align: center; text-transform: uppercase; }
  .file b { display: block; font-size: 15px; line-height: 20px; overflow-wrap: anywhere; }
  .file span { display: block; font-size: 13px; line-height: 18px; color: rgba(255,255,255,.5); }
  .conn { display: flex; align-items: center; gap: 8px; font-size: 13px; color: rgba(255,255,255,.5); }
  .conn i { width: 8px; height: 8px; border-radius: 50%; background: #4CAF50; }
  .actions { margin-top: auto; display: flex; flex-direction: column; gap: 10px; }
  .btn { height: 52px; border: 0; border-radius: 26px; background: #fff; color: #000; font: inherit; font-size: 16px; font-weight: 700; }
  .btn.gh { background: rgba(255,255,255,.1); color: #fff; }
  .btn:disabled { opacity: .6; }
  .res { width: 88px; height: 88px; border-radius: 50%; display: flex; align-items: center; justify-content: center; margin: 48px auto 6px; }
  .res svg { width: 46px; height: 46px; }
  .res.ok { background: rgba(76,175,80,.16); } .res.ok svg { fill: #7BD27F; }
  .res.bad { background: rgba(255,138,128,.14); } .res.bad svg { fill: #FF8A80; }
  #done h1, #done .sub { text-align: center; }
  #done .sub { font-size: 16px; line-height: 23px; }
  .err { min-height: 20px; font-size: 14px; line-height: 20px; color: #F28B82; text-align: center; }
</style>
</head>
<body>
<main class="pg">
  <div class="brand" data-t="app"></div>
  <section id="pick">
    <h1 data-t="title"></h1>
    <p class="sub limits"></p>
    <label class="drop">
      <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M14 2H6c-1.1 0-2 .9-2 2v16c0 1.1.9 2 2 2h12c1.1 0 2-.9 2-2V8l-6-6zm4 18H6V4h7v5h5v11zM8 12h8v2H8zm0 4h5v2H8z"/></svg>
      <b data-t="choose"></b>
      <span data-t="chooseSub"></span>
      <input id="file" type="file">
    </label>
    <div class="conn"><i></i><span data-t="connected"></span></div>
  </section>
  <section id="chosen" hidden>
    <h1 data-t="title"></h1>
    <p class="sub limits"></p>
    <div class="file"><i id="ext"></i><div><b id="fileName"></b><span id="fileSize"></span></div></div>
    <button id="another" type="button" class="btn gh" data-t="chooseAnother"></button>
    <div class="actions">
      <div class="conn"><i></i><span data-t="connected"></span></div>
      <button id="send" type="button" class="btn" data-t="send"></button>
    </div>
  </section>
  <section id="done" hidden>
    <div id="mark" class="res"><svg viewBox="0 0 24 24" aria-hidden="true"><path id="markPath" d=""/></svg></div>
    <h1 id="doneTitle"></h1>
    <p class="sub" id="doneBody"></p>
    <div class="actions">
      <p id="doneNote" class="sub" data-t="savedNote"></p>
      <button id="doneButton" type="button" class="btn" data-t="chooseAnother"></button>
    </div>
  </section>
  <p id="err" class="err" role="alert"></p>
</main>
<script>
'use strict';
const T = {
  app: '${text(R.string.app_name)}',
  title: '${text(R.string.web_sub_title)}',
  limits: '${text(limits)}',
  choose: '${text(R.string.web_sub_choose)}',
  chooseSub: '${text(R.string.web_font_choose_sub)}',
  chooseAnother: '${text(R.string.web_font_choose_another)}',
  connected: '${text(R.string.web_photo_connected)}',
  send: '${text(R.string.web_photo_send)}',
  sending: '${text(R.string.web_photo_sending)}',
  savedTitle: '${text(R.string.web_sub_saved_title)}',
  savedBody: '${text(R.string.web_sub_saved_body)}',
  savedNote: '${text(R.string.web_sub_saved_note)}',
  wrongTitle: '${text(R.string.web_sub_wrong_title)}',
  wrongBody: '${text(R.string.web_sub_wrong_body)}',
  wrongArchiveBody: '${text(R.string.web_sub_wrong_archive_body)}',
  tooBigTitle: '${text(R.string.web_sub_too_big_title)}',
  tooBigBody: '${text(R.string.web_sub_too_big_body)}',
  unreadableTitle: '${text(R.string.web_sub_unreadable_title)}',
  unreadableBody: '${text(R.string.web_sub_unreadable_body)}',
  closedTitle: '${text(R.string.web_sub_closed_title)}',
  closedBody: '${text(R.string.web_sub_closed_body)}',
  failed: '${text(R.string.web_sub_error_send)}'
};
const FILM = '${title.untrustedJsText()}', EPISODE = '${episodeCode.jsEscaped()}';
const MAX_BYTES = ${PhoneSubtitleStore.MAX_BYTES};
const MAX_MB = $maxMb, SEND_TIMEOUT_MS = 60000;
const TYPES = [${PhoneSubtitleStore.EXTENSIONS.joinToString { "'$it'" }}], ARCHIVES = ['zip', 'rar', '7z', 'gz', 'tar'];
const OK_PATH = 'M9 16.17L4.83 12l-1.42 1.41L9 19 21 7l-1.41-1.41z';
const BAD_PATH = 'M11 15h2v2h-2zm0-8h2v6h-2zm.99-5C6.47 2 2 6.48 2 12s4.47 10 9.99 10C17.52 22 22 17.52 22 12S17.52 2 11.99 2zM12 20c-4.42 0-8-3.58-8-8s3.58-8 8-8 8 3.58 8 8-3.58 8-8 8z';
const base = location.pathname.endsWith('/') ? location.pathname : location.pathname + '/';
const byId = (id) => document.getElementById(id);
const sendButton = byId('send'), anotherButton = byId('another');

// Fills %1${'$'}s / %2${'$'}d in [template] with [args]; an array argument is drawn bold. Only text nodes are made.
function fill(el, template, ...args) {
  el.textContent = '';
  template.split(/(%\d\${'$'}[sd])/).forEach((part) => {
    const slot = /^%(\d)\${'$'}[sd]${'$'}/.exec(part);
    const value = slot ? args[Number(slot[1]) - 1] : part;
    if (Array.isArray(value)) {
      const bold = document.createElement('b');
      bold.textContent = value[0];
      el.appendChild(bold);
    } else {
      el.appendChild(document.createTextNode(String(value)));
    }
  });
}
function sizeText(bytes) {
  return bytes >= 1048576 ? (bytes / 1048576).toFixed(1) + ' MB' : Math.max(1, Math.round(bytes / 1024)) + ' KB';
}

document.title = T.title;
document.querySelectorAll('[data-t]').forEach((el) => { el.textContent = T[el.dataset.t]; });
document.querySelectorAll('.limits').forEach((el) => {
  if (EPISODE) fill(el, T.limits, [FILM], EPISODE, MAX_MB); else fill(el, T.limits, [FILM], MAX_MB);
});

let chosen = null;

function show(id) { ['pick', 'chosen', 'done'].forEach((s) => { byId(s).hidden = s !== id; }); }
function setError(text) { byId('err').textContent = text || ''; }
function extension(name) { const dot = name.lastIndexOf('.'); return dot < 0 ? '' : name.slice(dot + 1).toLowerCase(); }

// A result screen. Only a refused file offers another: the page is over once a file arrived or the TV closed it.
function done(kind, title, body, ...args) {
  const ok = kind === 'saved';
  byId('mark').className = 'res ' + (ok ? 'ok' : 'bad');
  byId('markPath').setAttribute('d', ok ? OK_PATH : BAD_PATH);
  byId('doneTitle').textContent = title;
  fill(byId('doneBody'), body, ...args);
  byId('doneNote').hidden = !ok;
  byId('doneButton').hidden = kind !== 'refused';
  setError('');
  show('done');
}
function wrongFile(name) {
  done('refused', T.wrongTitle, ARCHIVES.includes(extension(name)) ? T.wrongArchiveBody : T.wrongBody, [name]);
}
function tooBig() { done('refused', T.tooBigTitle, T.tooBigBody, MAX_MB); }
function closed() { done('closed', T.closedTitle, T.closedBody); }

byId('file').addEventListener('change', (event) => {
  const file = event.target.files && event.target.files[0];
  event.target.value = '';
  if (!file) return;
  setError('');
  if (!TYPES.includes(extension(file.name))) return wrongFile(file.name);
  if (file.size > MAX_BYTES) return tooBig();
  chosen = file;
  byId('ext').textContent = extension(file.name);
  byId('fileName').textContent = file.name;
  byId('fileSize').textContent = sizeText(file.size);
  show('chosen');
});

sendButton.addEventListener('click', async () => {
  if (!chosen) return;
  const file = chosen;
  setError('');
  sendButton.disabled = true;
  anotherButton.disabled = true;
  sendButton.textContent = T.sending;
  try {
    const response = await fetch(base + 'subtitle?name=' + encodeURIComponent(file.name), {
      method: 'POST', headers: { 'Content-Type': 'application/octet-stream' }, body: file, cache: 'no-store',
      // A TV that went away mid-send (asleep, off the Wi-Fi) must not leave the page on "Sending…".
      signal: window.AbortSignal && AbortSignal.timeout ? AbortSignal.timeout(SEND_TIMEOUT_MS) : undefined
    });
    let answer = {};
    try { answer = await response.json(); } catch (e) { answer = {}; }
    switch (answer.result) {
      case '${SubtitleFileServer.SAVED}': done('saved', T.savedTitle, T.savedBody, [file.name], FILM); break;
      case '${SubtitleFileServer.NOT_SUBTITLE}': wrongFile(file.name); break;
      case '${SubtitleFileServer.TOO_BIG}': tooBig(); break;
      case '${SubtitleFileServer.UNREADABLE}': done('refused', T.unreadableTitle, T.unreadableBody); break;
      case '${SubtitleFileServer.EXPIRED}': closed(); break;
      default: setError(T.failed);
    }
  } catch (e) {
    // Too slow is worth another try; else nothing answers at this address any more: the panel on the TV is closed.
    if (e.name === 'TimeoutError') setError(T.failed); else closed();
  } finally {
    sendButton.disabled = false;
    anotherButton.disabled = false;
    sendButton.textContent = T.send;
  }
});

anotherButton.addEventListener('click', () => { setError(''); show('pick'); });
byId('doneButton').addEventListener('click', () => { setError(''); show('pick'); });
</script>
</body>
</html>
""".trimIndent()
    }

    /**
     * A title from an addon as [jsEscaped] text: a line break or other control character would end the string, and
     * "</script>" the whole script.
     */
    private fun String.untrustedJsText(): String =
        map { if (it.isISOControl() || it == '\u2028' || it == '\u2029') ' ' else it }.joinToString("")
            .jsEscaped()
            .replace("<", "\\u003C")
}
