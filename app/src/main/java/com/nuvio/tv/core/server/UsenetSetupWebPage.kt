package com.nuvio.tv.core.server

import android.content.Context
import com.nuvio.tv.R
import com.nuvio.tv.core.util.withAppLocale

/**
 * The phone page of [UsenetSetupServer] (Spec 163 U4, sandbox `spec-163-built-in-sources` stages u5-phone and
 * u11-phone; the Access headers page's type and controls). It opens on the profile's saved list (names and roles, each
 * with Edit) and its two add buttons; each opens a form (the phone's Back returns to the list):
 * - News server: address, port with TLS, connections, username, password, role (Main / Backup only).
 * - Indexer: address, API path, API key.
 * Edit fills the form from the list (never a password or key: left empty, the TV keeps the saved one). Test asks the
 * TV to test the form ("Signed in", or the indexer's id searches); Send to TV tests again and saves, then shows Saved
 * with Done (back to the list, read again). A failure is one line under the form.
 *
 * Inline only (the server's CSP allows nothing else); every text is an app string set through textContent from one
 * escaped JS object, and the TV's answers (the list included) are only ever set as textContent or form values, so
 * nothing is parsed as HTML. Secrets are password fields and are cleared once saved or when a form opens.
 */
object UsenetSetupWebPage {
    fun html(appContext: Context): String {
        val context = appContext.withAppLocale()
        fun text(id: Int): String = context.getString(id).jsEscaped()
        return """
<!DOCTYPE html>
<html ${context.htmlLangDir()}>
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="referrer" content="no-referrer">
<title></title>
<style>
${RTL_INPUT_CSS}
  * { box-sizing: border-box; margin: 0; padding: 0; -webkit-tap-highlight-color: transparent; }
  [hidden] { display: none !important; }
  html, body { background: #000; color: #fff; min-height: 100%; }
  body { font-family: Inter, -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif; }
  .pg { max-width: 480px; min-height: 100vh; min-height: 100dvh; margin: 0 auto; padding: 20px 18px 24px; display: flex; flex-direction: column; gap: 14px; }
  .brand { font-size: 15px; line-height: 20px; font-weight: 700; color: #fff; }
  section { flex: 1; display: flex; flex-direction: column; gap: 10px; }
  h1 { font-size: 26px; line-height: 32px; font-weight: 700; letter-spacing: -0.3px; }
  .sub { font-size: 14px; line-height: 20px; color: rgba(255,255,255,.5); }
  .c { text-align: center; }
  .lbl { font-size: 12px; line-height: 16px; font-weight: 600; letter-spacing: .4px; text-transform: uppercase; color: rgba(255,255,255,.5); margin-top: 4px; }
  .row { display: flex; gap: 8px; }
  .row > * { flex: 1; min-width: 0; }
  .fld { width: 100%; height: 50px; border: 0; border-radius: 16px; background: rgba(255,255,255,.08); box-shadow: inset 0 0 0 1.5px rgba(255,255,255,.35); color: #fff; font: inherit; font-size: 15px; font-weight: 500; padding: 0 14px; outline: none; }
  .fld:focus { box-shadow: inset 0 0 0 1.5px #fff; }
  .fld::placeholder { color: rgba(255,255,255,.4); }
  .chips { display: flex; gap: 8px; }
  .chip { height: 36px; border: 0; border-radius: 18px; padding: 0 16px; background: rgba(255,255,255,.1); color: #fff; font: inherit; font-size: 14px; font-weight: 600; }
  .chip.on { background: #fff; color: #000; }
  .lnk { align-self: flex-start; border: 0; background: none; font: inherit; font-size: 14px; line-height: 20px; font-weight: 600; color: #9EC3D8; padding: 2px 0; }
  .lnk:disabled { opacity: .6; }
  .ok { display: flex; align-items: center; gap: 8px; font-size: 13px; line-height: 18px; font-weight: 600; color: #7BD27F; }
  .ok i { width: 8px; height: 8px; border-radius: 50%; background: #4CAF50; flex: none; }
  .actions { margin-top: auto; display: flex; flex-direction: column; gap: 10px; padding-top: 6px; }
  .btn { height: 52px; border: 0; border-radius: 26px; background: #fff; color: #000; font: inherit; font-size: 16px; font-weight: 700; }
  .btn.gh { background: rgba(255,255,255,.1); color: #fff; }
  .btn:disabled { opacity: .6; }
  .res { width: 88px; height: 88px; border-radius: 50%; display: flex; align-items: center; justify-content: center; margin: 48px auto 6px; background: rgba(76,175,80,.16); }
  .res svg { width: 46px; height: 46px; fill: #7BD27F; }
  .err { min-height: 20px; font-size: 14px; line-height: 20px; color: #FF8A80; }
  .item { display: flex; gap: 8px; align-items: center; }
  .item .fld { flex: 1; min-width: 0; display: flex; align-items: center; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
  .item .chip { flex: none; }
  .none { font-size: 14px; line-height: 20px; color: rgba(255,255,255,.5); }
</style>
</head>
<body>
<main class="pg">
  <div class="brand" data-t="app"></div>
  <section id="list">
    <h1 data-t="listTitle"></h1>
    <p class="sub" id="listSub"></p>
    <div class="lbl" data-t="servers"></div>
    <div id="sList"></div>
    <div class="lbl" data-t="indexers"></div>
    <div id="iList"></div>
    <p id="listErr" class="err" role="alert"></p>
    <div class="actions">
      <button id="addServer" type="button" class="btn" data-t="serverTitle"></button>
      <button id="addIndexer" type="button" class="btn gh" data-t="indexerTitle"></button>
    </div>
  </section>
  <section id="server" hidden>
    <h1 id="sTitle"></h1>
    <p class="sub" id="sSub"></p>
    <div class="lbl" data-t="address"></div>
    <input id="sHost" dir="ltr" data-ph="ltr" class="fld" type="text" inputmode="url" autocomplete="off" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="news.example.com">
    <div class="row">
      <div><div class="lbl" data-t="port"></div><input id="sPort" dir="ltr" class="fld" type="number" inputmode="numeric" value="563"></div>
      <div><div class="lbl" data-t="connections"></div><input id="sConn" dir="ltr" class="fld" type="number" inputmode="numeric" value="8"></div>
    </div>
    <div class="chips"><button type="button" class="chip on" id="sTls" data-t="tls"></button></div>
    <div class="lbl" data-t="username"></div>
    <input id="sUser" dir="ltr" class="fld" type="text" autocomplete="off" autocapitalize="none" autocorrect="off" spellcheck="false">
    <div class="lbl" data-t="password"></div>
    <input id="sPass" dir="ltr" class="fld" type="password" autocomplete="off">
    <div class="lbl" data-t="role"></div>
    <div class="chips"><button type="button" class="chip on" id="sMain" data-t="main"></button><button type="button" class="chip" id="sBackup" data-t="backup"></button></div>
    <button type="button" class="lnk" id="sTest" data-t="test"></button>
  </section>
  <section id="indexer" hidden>
    <h1 id="iTitle"></h1>
    <p class="sub" id="iSub"></p>
    <div class="lbl" data-t="address"></div>
    <input id="iUrl" dir="ltr" data-ph="ltr" class="fld" type="url" inputmode="url" autocomplete="off" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="https://">
    <div class="lbl" data-t="apiPath"></div>
    <input id="iPath" dir="ltr" class="fld" type="text" autocomplete="off" autocapitalize="none" autocorrect="off" spellcheck="false" value="/api">
    <div class="lbl" data-t="apiKey"></div>
    <input id="iKey" dir="ltr" class="fld" type="password" autocomplete="off">
    <button type="button" class="lnk" id="iTest" data-t="test"></button>
  </section>
  <section id="saved" hidden>
    <div class="res"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M9 16.17L4.83 12l-1.42 1.41L9 19 21 7l-1.41-1.41z"/></svg></div>
    <h1 class="c" data-t="savedTitle"></h1>
    <div class="actions"><button id="done" type="button" class="btn gh" data-t="done"></button></div>
  </section>
  <div class="actions" id="sendBox" hidden>
    <div id="ok" class="ok" hidden><i></i><span id="okText"></span></div>
    <p id="err" class="err" role="alert"></p>
    <button id="send" type="button" class="btn" data-t="send"></button>
  </div>
</main>
<script>
'use strict';
const T = {
  app: '${text(R.string.app_name)}',
  listTitle: '${text(R.string.web_usenet_list_title)}',
  listProfile: '${text(R.string.web_usenet_list_profile)}',
  listSub: '${text(R.string.web_usenet_list_sub)}',
  listEmpty: '${text(R.string.web_usenet_list_empty)}',
  servers: '${text(R.string.usenet_servers_section)}',
  indexers: '${text(R.string.usenet_indexers_section)}',
  main: '${text(R.string.web_usenet_main)}',
  edit: '${text(R.string.web_usenet_edit)}',
  editServerTitle: '${text(R.string.web_usenet_edit_server_title)}',
  editServerSub: '${text(R.string.web_usenet_edit_server_sub)}',
  editIndexerTitle: '${text(R.string.web_usenet_edit_indexer_title)}',
  editIndexerSub: '${text(R.string.web_usenet_edit_indexer_sub)}',
  unchanged: '${text(R.string.web_usenet_unchanged)}',
  done: '${text(R.string.usenet_done)}',
  serverTitle: '${text(R.string.web_usenet_server_title)}',
  serverSub: '${text(R.string.web_usenet_server_sub)}',
  indexerTitle: '${text(R.string.web_usenet_indexer_title)}',
  indexerSub: '${text(R.string.web_usenet_indexer_sub)}',
  address: '${text(R.string.web_usenet_address)}',
  port: '${text(R.string.web_usenet_port)}',
  connections: '${text(R.string.web_usenet_connections)}',
  tls: '${text(R.string.web_usenet_tls)}',
  username: '${text(R.string.web_usenet_username)}',
  password: '${text(R.string.web_usenet_password)}',
  role: '${text(R.string.web_usenet_role)}',
  backup: '${text(R.string.web_usenet_backup)}',
  apiPath: '${text(R.string.web_usenet_api_path)}',
  apiKey: '${text(R.string.web_usenet_api_key)}',
  test: '${text(R.string.web_usenet_test)}',
  testing: '${text(R.string.web_usenet_testing)}',
  send: '${text(R.string.web_photo_send)}',
  signedIn: '${text(R.string.web_usenet_signed_in)}',
  answered: '${text(R.string.web_usenet_answered)}',
  searchesBy: '${text(R.string.web_usenet_searches_by)}',
  savedTitle: '${text(R.string.web_tmdb_saved_title)}',
  INVALID_server: '${text(R.string.web_usenet_error_invalid_server)}',
  INVALID_indexer: '${text(R.string.web_usenet_error_invalid_indexer)}',
  UNREACHABLE: '${text(R.string.web_usenet_error_unreachable)}',
  TLS: '${text(R.string.web_usenet_error_tls)}',
  AUTH_server: '${text(R.string.web_usenet_error_auth_server)}',
  AUTH_indexer: '${text(R.string.web_usenet_error_auth_indexer)}',
  REFUSED: '${text(R.string.web_usenet_error_refused)}',
  PRIVATE_NETWORK: '${text(R.string.web_usenet_error_private)}',
  LIMIT: '${text(R.string.web_usenet_error_limit)}',
  RESPONSE: '${text(R.string.web_usenet_error_response)}',
  GONE: '${text(R.string.web_usenet_error_gone)}',
  REENTER_server: '${text(R.string.web_usenet_error_reenter_server)}',
  REENTER_indexer: '${text(R.string.web_usenet_error_reenter_indexer)}',
  listError: '${text(R.string.web_usenet_error_list)}',
  unreadable: '${text(R.string.web_usenet_error_unreadable)}',
  saveFailed: '${text(R.string.web_usenet_error_save)}',
  expired: '${text(R.string.web_photo_error_expired)}',
  failed: '${text(R.string.web_usenet_error_send)}'
};
// The TV may test an indexer twice (caps, then a search), 25 s each.
const SEND_TIMEOUT_MS = 70000;
const STATUS_TEXT = { 503: 'unreadable', 500: 'saveFailed', 404: 'expired', 410: 'expired' };
const base = location.pathname.endsWith('/') ? location.pathname : location.pathname + '/';
const byId = (id) => document.getElementById(id);
let kind = 'server', tls = true, backup = false, busy = false, editRef = '', view = 'list';

document.title = T.listTitle;
document.querySelectorAll('[data-t]').forEach((el) => { el.textContent = T[el.dataset.t]; });

function clearResult() { byId('ok').hidden = true; byId('err').textContent = ''; }
function toggle(id, on) { byId(id).classList.toggle('on', on); }
function setTls(on) { tls = on; toggle('sTls', on); }
function setBackup(on) { backup = on; toggle('sMain', !on); toggle('sBackup', on); }

// One view at a time: the list, a form, or Saved. The send box belongs to the forms.
function show(next) {
  view = next;
  ['list', 'server', 'indexer', 'saved'].forEach((id) => { byId(id).hidden = id !== next; });
  byId('sendBox').hidden = next !== 'server' && next !== 'indexer';
  document.title = next === 'server' ? byId('sTitle').textContent
    : next === 'indexer' ? byId('iTitle').textContent : T.listTitle;
  clearResult();
}

function item(label, onEdit) {
  const row = document.createElement('div');
  row.className = 'item';
  const name = document.createElement('div');
  name.className = 'fld';
  name.textContent = label;
  const edit = document.createElement('button');
  edit.type = 'button';
  edit.className = 'chip';
  edit.textContent = T.edit;
  edit.addEventListener('click', onEdit);
  row.append(name, edit);
  return row;
}
function none() {
  const p = document.createElement('p');
  p.className = 'none';
  p.textContent = T.listEmpty;
  return p;
}

async function loadList() {
  byId('listErr').textContent = '';
  let status = 0, list = {};
  try {
    const response = await fetch(base + 'list', { cache: 'no-store' });
    status = response.status;
    list = await response.json().catch(() => ({}));
  } catch (e) {
    status = 0;
  }
  if (status !== 200) {
    byId('listErr').textContent = T[STATUS_TEXT[status] === 'unreadable' ? 'listError' : STATUS_TEXT[status]] || T.failed;
    return;
  }
  const profile = String(list.profile || '');
  byId('listSub').textContent = (profile ? T.listProfile.split('%1${'$'}s').join(profile) + ' ' : '') + T.listSub;
  const servers = Array.isArray(list.servers) ? list.servers : [];
  const indexers = Array.isArray(list.indexers) ? list.indexers : [];
  byId('sList').replaceChildren(...(servers.length ? servers.map((s) =>
    item(String(s.name || s.host || '') + ' · ' + (s.backup === true ? T.backup : T.main), () => openServer(s))) : [none()]));
  byId('iList').replaceChildren(...(indexers.length ? indexers.map((i) =>
    item(String(i.name || ''), () => openIndexer(i))) : [none()]));
}

// A form opens as a history entry, so the phone's Back returns to the list.
function openForm(next) {
  if (busy) return;
  if (view === 'list') history.pushState({ form: true }, '');
  show(next);
}
function openServer(saved) {
  kind = 'server';
  editRef = saved ? String(saved.ref || '') : '';
  byId('sTitle').textContent = saved ? T.editServerTitle : T.serverTitle;
  byId('sSub').textContent = saved ? T.editServerSub : T.serverSub;
  byId('sHost').value = saved ? String(saved.host || '') : '';
  setTls(saved ? saved.tls !== false : true);
  byId('sPort').value = saved ? String(Number(saved.port) || '') : (tls ? '563' : '119');
  byId('sConn').value = saved ? String(Number(saved.connections) || '') : '8';
  byId('sUser').value = saved ? String(saved.username || '') : '';
  byId('sPass').value = '';
  byId('sPass').placeholder = saved ? T.unchanged : '';
  setBackup(saved ? saved.backup === true : false);
  openForm('server');
}
function openIndexer(saved) {
  kind = 'indexer';
  editRef = saved ? String(saved.ref || '') : '';
  byId('iTitle').textContent = saved ? T.editIndexerTitle : T.indexerTitle;
  byId('iSub').textContent = saved ? T.editIndexerSub : T.indexerSub;
  byId('iUrl').value = saved ? String(saved.url || '') : '';
  byId('iUrl').placeholder = saved ? T.unchanged : 'https://';
  byId('iPath').value = saved ? String(saved.apiPath || '/api') : '/api';
  byId('iKey').value = '';
  byId('iKey').placeholder = saved ? T.unchanged : '';
  openForm('indexer');
}
function backToList() {
  byId('sPass').value = '';
  byId('iKey').value = '';
  show('list');
  loadList();
}
// Back during a send: the browser already popped the form's entry, so put it back (the answer belongs to this form).
window.addEventListener('popstate', () => {
  if (busy) history.pushState({ form: true }, '');
  else if (view !== 'list') backToList();
});

byId('addServer').addEventListener('click', () => openServer(null));
byId('addIndexer').addEventListener('click', () => openIndexer(null));
byId('sTls').addEventListener('click', () => { setTls(!tls); byId('sPort').value = tls ? '563' : '119'; clearResult(); });
byId('sMain').addEventListener('click', () => setBackup(false));
byId('sBackup').addEventListener('click', () => setBackup(true));
document.querySelectorAll('input').forEach((el) => el.addEventListener('input', clearResult));

function form(save) {
  if (kind === 'server') {
    return { path: 'server', body: {
      host: byId('sHost').value.trim(), port: Number(byId('sPort').value) || 0, tls: tls,
      connections: Number(byId('sConn').value) || 0, username: byId('sUser').value, password: byId('sPass').value,
      backup: backup, save: save, ref: editRef
    } };
  }
  return { path: 'indexer', body: {
    url: byId('iUrl').value.trim(), apiPath: byId('iPath').value.trim(), apiKey: byId('iKey').value.trim(), save: save, ref: editRef
  } };
}

function passedText(answer, sentKind) {
  if (sentKind === 'server') return T.signedIn;
  const ids = Array.isArray(answer.searchesBy) ? answer.searchesBy.map(String).slice(0, 3) : [];
  return ids.length ? T.answered + ' · ' + T.searchesBy + ' ' + ids.join(', ') : T.answered;
}

async function run(save) {
  if (busy) return;
  busy = true;
  clearResult();
  const sentKind = kind;
  const testButton = byId(sentKind === 'server' ? 'sTest' : 'iTest');
  const sendButton = byId('send');
  testButton.disabled = true;
  sendButton.disabled = true;
  if (!save) testButton.textContent = T.testing;
  const request = form(save);
  let status = 0, answer = {};
  try {
    const response = await fetch(base + request.path, {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(request.body), cache: 'no-store',
      signal: window.AbortSignal && AbortSignal.timeout ? AbortSignal.timeout(SEND_TIMEOUT_MS) : undefined
    });
    status = response.status;
    answer = await response.json().catch(() => ({}));
  } catch (e) {
    status = 0;
  }
  busy = false;
  testButton.disabled = false;
  sendButton.disabled = false;
  testButton.textContent = T.test;
  if (status === 200 && answer.saved === true) {
    // Saved: the secrets leave this page now.
    byId('sPass').value = '';
    byId('iKey').value = '';
    show('saved');
    return;
  }
  if (status === 200) {
    byId('okText').textContent = passedText(answer, sentKind);
    byId('ok').hidden = false;
    return;
  }
  const problem = String(answer.problem || '');
  const text = status === 422
    ? (T[problem + '_' + sentKind] || T[problem] || T.failed)
    : (T[STATUS_TEXT[status]] || T.failed);
  byId('err').textContent = text;
}

byId('sTest').addEventListener('click', () => run(false));
byId('iTest').addEventListener('click', () => run(false));
byId('send').addEventListener('click', () => run(true));
// Done: back to the list (through history when a form entry sits on it, so Back stays in step).
byId('done').addEventListener('click', () => { if (history.state && history.state.form) history.back(); else backToList(); });

show('list');
loadList();
</script>
</body>
</html>
""".trimIndent()
    }
}
