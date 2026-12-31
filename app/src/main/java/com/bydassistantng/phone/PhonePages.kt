package com.bydassistantng.phone

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * The two pages the car serves to a phone: one to type an API key on, one to send an APK from. Each is a single file
 * (its style and its script are in it), because the phone has only the car to ask and the car serves nothing else.
 * The words come from the app's own strings, in the app's language, and are passed in: nothing here knows Android.
 *
 * A page is at the car's address and port and nothing after it. What lets it do anything is the session's code
 * ([PhoneLinkSession]), which it finds after the `#` of the address the QR code holds, takes out of the address bar,
 * and sends with each request; opened from an address typed by hand, the APK page asks for the code instead.
 *
 * The APK page also has the apps that are on the car, in a sheet that comes up over the page: a wall of flat square
 * tiles, one for each app, under two tabs (what the user installed, and everything). A tile picked brings up a bar with
 * what can be done with that app: uninstall it, or enable it on the passenger screen.
 */
internal object PhonePages {
    /** What both pages need to be laid out in the app's language. */
    class Layout(val language: String, val rightToLeft: Boolean, val appName: String)

    class KeyText(
        val title: String,
        val intro: String,
        val field: String,
        val send: String,
        val done: String,
        val empty: String,
        val tooLong: String,
        val rescan: String,
        val failed: String,
    )

    class ApkText(
        val title: String,
        val intro: String,
        val choose: String,
        val sending: String,
        val installing: String,
        val done: String,
        val handed: String,
        val another: String,
        val tooBig: String,
        val rescan: String,
        val failed: String,
        val codeLabel: String,
        val codeContinue: String,
        val wrongCode: String,
        val apps: AppsText,
    )

    /** The words of the sheet that lists the apps on the car. `{app}`, `{n}` and `{v}` stand for what the page puts in. */
    class AppsText(
        val title: String,
        val tabUser: String,
        val tabAll: String,
        val loading: String,
        val empty: String,
        val chipNew: String,
        val chipSystem: String,
        val version: String,
        val system: String,
        val own: String,
        val passenger: String,
        val passengerWorking: String,
        val passengerDone: String,
        val uninstall: String,
        val uninstalling: String,
        val uninstallAsk: String,
        val uninstallBody: String,
        val uninstalled: String,
        val uninstallHanded: String,
        val cancel: String,
        val close: String,
    )

    class PlaceText(
        val title: String,
        val intro: String,
        val field: String,
        val name: String,
        val go: String,
        val save: String,
        val working: String,
        val going: String,
        val saved: String,
        val empty: String,
        val needName: String,
        val rescan: String,
        val failed: String,
        val codeLabel: String,
        val codeContinue: String,
        val wrongCode: String,
    )

    fun placePage(layout: Layout, text: PlaceText): String = shell(
        layout,
        text.title,
        """
        <p id="intro">${escape(text.intro)}</p>
        <form id="gate" autocomplete="off" hidden>
          <label for="code">${escape(text.codeLabel)}</label>
          <input id="code" type="text" inputmode="numeric" maxlength="7" dir="ltr">
          <button type="submit">${escape(text.codeContinue)}</button>
        </form>
        <form id="place" autocomplete="off" hidden>
          <label for="where">${escape(text.field)}</label>
          <textarea id="where" rows="3" dir="auto" maxlength="2000"></textarea>
          <button id="go" type="submit">${escape(text.go)}</button>
          <label for="called" class="later">${escape(text.name)}</label>
          <input id="called" type="text" dir="auto" maxlength="40">
          <button id="keep" type="button" class="quiet">${escape(text.save)}</button>
        </form>
        <p id="message" role="status"></p>
        """,
        buildJsonObject {
            put("working", text.working)
            put("going", text.going)
            put("saved", text.saved)
            put("empty", text.empty)
            put("needName", text.needName)
            put("rescan", text.rescan)
            put("failed", text.failed)
            put("wrongCode", text.wrongCode)
        }.toString(),
        PLACE_SCRIPT,
    )

    fun keyPage(layout: Layout, text: KeyText): String = shell(
        layout,
        text.title,
        """
        <p id="intro">${escape(text.intro)}</p>
        <form id="form" autocomplete="off">
          <label for="key">${escape(text.field)}</label>
          <input id="key" type="text" inputmode="text" autocapitalize="off" autocorrect="off" spellcheck="false" dir="ltr">
          <button id="send" type="submit">${escape(text.send)}</button>
        </form>
        <p id="message" role="status"></p>
        """,
        buildJsonObject {
            put("done", text.done)
            put("empty", text.empty)
            put("tooLong", text.tooLong)
            put("rescan", text.rescan)
            put("failed", text.failed)
        }.toString(),
        KEY_SCRIPT,
    )

    fun apkPage(layout: Layout, text: ApkText): String = shell(
        layout,
        text.title,
        """
        <p id="intro">${escape(text.intro)}</p>
        <form id="gate" autocomplete="off" hidden>
          <label for="code">${escape(text.codeLabel)}</label>
          <input id="code" type="text" inputmode="numeric" maxlength="7" dir="ltr">
          <button type="submit">${escape(text.codeContinue)}</button>
        </form>
        <div id="upload" hidden>
          <label class="file" id="pick"><input id="file" type="file" accept=".apk,application/vnd.android.package-archive">${escape(text.choose)}</label>
          <p id="name" dir="ltr"></p>
          <div id="bar" hidden><div id="fill"></div></div>
          <button id="appsOpen" type="button" class="quiet">${escape(text.apps.title)}</button>
        </div>
        <p id="message" role="status"></p>
        <section id="sheet" class="sheet" hidden role="dialog" aria-modal="true" aria-labelledby="sheetTitle">
          <div class="sheetIn">
            <header class="sheetHead">
              <h2 id="sheetTitle">${escape(text.apps.title)}</h2>
              <button id="sheetClose" type="button" class="x" aria-label="${escape(text.apps.close)}">&#10005;</button>
            </header>
            <div class="tabs">
              <button id="tabMine" type="button" class="tab on"></button>
              <button id="tabAll" type="button" class="tab"></button>
            </div>
            <p id="sheetSay" role="status"></p>
            <p id="sheetNone" hidden>${escape(text.apps.empty)}</p>
            <div id="tiles" class="tiles"></div>
          </div>
          <div id="actions" class="appbar" hidden>
            <strong id="actName"></strong>
            <span id="actAbout"></span>
            <p id="actAsk"></p>
            <button id="actPassenger" type="button" class="quiet">${escape(text.apps.passenger)}</button>
            <div class="pair">
              <button id="actCancel" type="button" class="quiet">${escape(text.apps.cancel)}</button>
              <button id="actRemove" type="button" class="danger">${escape(text.apps.uninstall)}</button>
            </div>
          </div>
        </section>
        """,
        buildJsonObject {
            putJsonObject("apps") {
                put("tabUser", text.apps.tabUser)
                put("tabAll", text.apps.tabAll)
                put("loading", text.apps.loading)
                put("chipNew", text.apps.chipNew)
                put("chipSystem", text.apps.chipSystem)
                put("version", text.apps.version)
                put("system", text.apps.system)
                put("own", text.apps.own)
                put("passenger", text.apps.passenger)
                put("passengerWorking", text.apps.passengerWorking)
                put("passengerDone", text.apps.passengerDone)
                put("uninstall", text.apps.uninstall)
                put("uninstalling", text.apps.uninstalling)
                put("uninstallAsk", text.apps.uninstallAsk)
                put("uninstallBody", text.apps.uninstallBody)
                put("uninstalled", text.apps.uninstalled)
                put("uninstallHanded", text.apps.uninstallHanded)
                put("cancel", text.apps.cancel)
                put("close", text.apps.close)
            }
            put("choose", text.choose)
            put("sending", text.sending)
            put("installing", text.installing)
            put("done", text.done)
            put("handed", text.handed)
            put("another", text.another)
            put("tooBig", text.tooBig)
            put("rescan", text.rescan)
            put("failed", text.failed)
            put("wrongCode", text.wrongCode)
        }.toString(),
        APK_SCRIPT,
    )

    private fun shell(layout: Layout, title: String, body: String, words: String, script: String): String = """
<!DOCTYPE html>
<html lang="${escape(layout.language)}" dir="${if (layout.rightToLeft) "rtl" else "ltr"}">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>${escape(title)}</title>
<style>
:root { color-scheme: dark; }
* { box-sizing: border-box; }
[hidden] { display: none !important; }
body { margin: 0; padding: 24px 20px 40px; background: #0e1012; color: #e9edf0; font: 17px/1.5 system-ui, -apple-system, "Segoe UI", Roboto, sans-serif; }
main { max-width: 520px; margin: 0 auto; }
.app { color: #8b959c; font-size: 14px; margin: 0 0 6px; }
h1 { font-size: 26px; line-height: 1.25; margin: 0 0 14px; }
p { margin: 0 0 18px; color: #c3cbd0; }
label { display: block; font-size: 15px; color: #8b959c; margin-bottom: 6px; }
input[type=text] { width: 100%; padding: 14px; font: inherit; color: #e9edf0; background: #1a1e22; border: 1px solid #343b41; border-radius: 14px; }
input[type=text]:focus { outline: 2px solid #2fd1be; border-color: transparent; }
textarea { width: 100%; padding: 14px; font: inherit; color: #e9edf0; background: #1a1e22; border: 1px solid #343b41; border-radius: 14px; resize: vertical; }
textarea:focus { outline: 2px solid #2fd1be; border-color: transparent; }
label.later { margin-top: 30px; }
#code { font-size: 26px; letter-spacing: 6px; text-align: center; }
button, .file { display: block; width: 100%; margin-top: 16px; padding: 15px; font: inherit; font-weight: 600; text-align: center; color: #04201c; background: #2fd1be; border: 0; border-radius: 14px; }
button:disabled, .file.off { opacity: .45; }
.file input { position: absolute; width: 1px; height: 1px; opacity: 0; }
#bar { height: 10px; background: #1a1e22; border-radius: 5px; overflow: hidden; margin: 18px 0; }
#fill { height: 100%; width: 0; background: #2fd1be; }
#message { margin-top: 18px; font-weight: 600; color: #e9edf0; min-height: 1.5em; }
#message.bad { color: #ff9c8a; }
#name { color: #8b959c; font-size: 15px; word-break: break-all; margin-top: 14px; }
button.quiet { background: #1a1e22; color: #e9edf0; border: 1px solid #343b41; }
.sheet { position: fixed; top: 0; right: 0; bottom: 0; left: 0; z-index: 5; display: flex; flex-direction: column; background: #000; color: #fff; transform: translateY(100%); transition: transform .3s cubic-bezier(.1, .9, .2, 1); font-family: "Segoe UI", "Segoe WP", system-ui, -apple-system, Roboto, sans-serif; }
.sheet.open { transform: none; }
.sheetIn { flex: 1; overflow-y: auto; -webkit-overflow-scrolling: touch; width: 100%; max-width: 640px; margin: 0 auto; padding: 18px 16px 24px; }
.sheetHead { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; }
.sheet h2 { margin: 0; font-size: 38px; line-height: 1.1; font-weight: 200; letter-spacing: -.5px; text-transform: lowercase; }
.sheet .x { flex: none; width: 44px; height: 44px; margin: 0; padding: 0; border: 2px solid #fff; border-radius: 50%; background: none; color: #fff; font-size: 17px; font-weight: 400; }
.tabs { display: flex; gap: 22px; margin: 14px 0 12px; overflow-x: auto; }
.sheet .tab { flex: none; width: auto; margin: 0; padding: 4px 0; border: 0; border-radius: 0; background: none; color: #6b6b6b; font-size: 22px; font-weight: 300; white-space: nowrap; text-transform: lowercase; }
.sheet .tab.on { color: #fff; }
#sheetSay { margin: 0 0 12px; min-height: 1.4em; color: #c8c8c8; font-size: 15px; font-weight: 400; }
#sheetSay.bad { color: #ff9c8a; }
#sheetNone { color: #8a8a8a; font-size: 16px; }
.tiles { display: grid; grid-template-columns: repeat(3, 1fr); gap: 6px; }
@media (min-width: 520px) { .tiles { grid-template-columns: repeat(4, 1fr); } }
.sheet .tile { position: relative; display: block; width: 100%; margin: 0; padding: 0; border: 0; border-radius: 0; background: var(--c, #0050ef); color: #fff; overflow: hidden; font-weight: 400; transition: transform .12s; }
.sheet .tile::before { content: ''; display: block; padding-top: 100%; }
.sheet .tile:active { transform: scale(.94); }
.sheet .tile.sel { outline: 3px solid #fff; outline-offset: -3px; }
.tile img { position: absolute; left: 50%; top: 42%; width: 48%; height: 48%; transform: translate(-50%, -50%); object-fit: contain; }
.tile .n { position: absolute; left: 8px; right: 8px; bottom: 6px; font-size: 13px; line-height: 1.25; text-align: start; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.tile .flag { position: absolute; top: 0; right: 0; padding: 2px 6px; background: rgba(0, 0, 0, .4); font-size: 10px; letter-spacing: .5px; text-transform: uppercase; }
.appbar { flex: none; background: #1f1f1f; padding: 14px 16px 16px; padding-bottom: calc(16px + env(safe-area-inset-bottom)); }
.appbar > * { max-width: 608px; margin-left: auto; margin-right: auto; }
.appbar strong { display: block; font-size: 20px; font-weight: 600; }
.appbar span { display: block; color: #a0a0a0; font-size: 13px; word-break: break-all; }
.appbar p { margin: 8px auto 0; color: #e0e0e0; font-size: 15px; }
.appbar p:empty { display: none; }
.appbar button { margin-top: 12px; border-radius: 0; }
.appbar .quiet { background: none; color: #fff; border: 2px solid #fff; font-weight: 400; }
.appbar .danger { background: #e51400; color: #fff; }
.pair { display: flex; gap: 10px; }
.pair button { flex: 1; }
</style>
</head>
<body>
<main>
<p class="app">${escape(layout.appName)}</p>
<h1>${escape(title)}</h1>
$body
</main>
<script>
(function () {
const T = ${words.replace("<", "\\u003c")};
const message = document.getElementById('message');
function say(text, bad) { message.textContent = text; message.className = bad ? 'bad' : ''; }
$SHARED_SCRIPT
$script
})();
</script>
</body>
</html>
""".trimStart()

    /** Text for between tags or inside a quoted attribute. */
    internal fun escape(text: String): String = buildString(text.length) {
        for (c in text) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(c)
            }
        }
    }

    // What came after the `#` of the scanned address: the session's code, and for a key its pad after a dot. It is taken out
    // of the address bar at once, and kept for this tab only so that a reload does not lose it. Every request carries the
    // code in a header: the address stays clean, and nothing is left for the browser to send again by itself.
    private const val SHARED_SCRIPT = """
let code = '', extra = '';
(function () {
  let kept = '';
  try { kept = sessionStorage.getItem('car') || ''; } catch (e) {}
  const hash = location.hash.slice(1);
  if (hash) {
    kept = hash;
    try { sessionStorage.setItem('car', hash); } catch (e) {}
    try { history.replaceState(null, '', location.pathname); } catch (e) {}
  }
  const dot = kept.indexOf('.');
  code = dot < 0 ? kept : kept.slice(0, dot);
  extra = dot < 0 ? '' : kept.slice(dot + 1);
})();
function forget() { code = ''; extra = ''; try { sessionStorage.removeItem('car'); } catch (e) {} }
function ask(path, options) {
  options = options || {};
  options.headers = Object.assign({ 'X-Car-Code': code }, options.headers || {});
  return fetch(path, options);
}
"""

    // The key never leaves the phone as it was typed: each byte is combined with a byte of the pad from the address's
    // fragment (see OneTimePad). Without the code and the pad, which only the QR code carries, nothing is sent at all.
    private const val KEY_SCRIPT = """
function pad() {
  try {
    const text = atob(extra.replace(/-/g, '+').replace(/_/g, '/'));
    return Uint8Array.from(text, c => c.charCodeAt(0));
  } catch (e) { return new Uint8Array(0); }
}
const secret = pad();
const form = document.getElementById('form'), field = document.getElementById('key'), send = document.getElementById('send');
function stop() { forget(); send.disabled = true; field.disabled = true; say(T.rescan, true); }
if (!code || !secret.length) stop();
else ask('status').then((answer) => { if (!answer.ok) stop(); }).catch(stop);
form.addEventListener('submit', async (event) => {
  event.preventDefault();
  const bytes = new TextEncoder().encode(field.value.trim());
  if (!bytes.length) return say(T.empty, true);
  if (bytes.length > secret.length) return say(T.tooLong, true);
  let hex = '';
  for (let i = 0; i < bytes.length; i++) hex += (bytes[i] ^ secret[i]).toString(16).padStart(2, '0');
  send.disabled = true;
  try {
    const answer = await ask('key', { method: 'POST', body: hex, headers: { 'Content-Type': 'text/plain' } });
    const result = await answer.json();
    if (result.ok) { forget(); field.value = ''; field.disabled = true; say(T.done, false); }
    else if (answer.status === 403 || answer.status === 410 || answer.status === 404) stop();
    else { send.disabled = false; say(T.failed, true); }
  } catch (e) { stop(); }
});
"""

    // A link or an address is sent as it is, and the car's answer says what became of it.
    private const val PLACE_SCRIPT = """
const gate = document.getElementById('gate'), entry = document.getElementById('code'), place = document.getElementById('place');
const where = document.getElementById('where'), called = document.getElementById('called');
const go = document.getElementById('go'), keep = document.getElementById('keep');
function over() { forget(); gate.hidden = true; place.hidden = true; say(T.rescan, true); }
async function open(typed) {
  try {
    const answer = await ask('status');
    if (answer.ok) { gate.hidden = true; place.hidden = false; say('', false); return; }
    if ((await answer.json()).error === 'code') {
      forget(); entry.value = ''; gate.hidden = false; place.hidden = true;
      return say(typed ? T.wrongCode : '', typed);
    }
  } catch (e) {}
  over();
}
if (code) open(false); else gate.hidden = false;
gate.addEventListener('submit', (event) => {
  event.preventDefault();
  code = entry.value.replace(/\D/g, '');
  if (code.length !== 6) { code = ''; return say(T.wrongCode, true); }
  try { sessionStorage.setItem('car', code); } catch (e) {}
  open(true);
});
async function send(save) {
  const text = where.value.trim(), name = called.value.trim();
  if (!text) return say(T.empty, true);
  if (save && !name) return say(T.needName, true);
  go.disabled = keep.disabled = true; say(T.working, false);
  try {
    const answer = await ask('place', { method: 'POST', body: JSON.stringify({ text: text, name: name, save: String(save) }), headers: { 'Content-Type': 'application/json' } });
    if (answer.status === 403 || answer.status === 410 || answer.status === 404) return over();
    const result = answer.ok ? await answer.json() : {};
    if (result.state === 'going') say(T.going, false);
    else if (result.state === 'saved') { say(T.saved, false); called.value = ''; }
    else say(result.detail || T.failed, true);
  } catch (e) { return over(); }
  finally { go.disabled = keep.disabled = false; }
}
place.addEventListener('submit', (event) => { event.preventDefault(); send(false); });
keep.addEventListener('click', () => send(true));
"""

    // Opened from the QR code the page has the code already; opened from a typed address it asks for the one on the car's
    // screen. The file then goes up as it is, with its progress shown, and the page asks the car how the install is going.
    private const val APK_SCRIPT = """
const gate = document.getElementById('gate'), entry = document.getElementById('code'), upload = document.getElementById('upload');
const file = document.getElementById('file'), pick = document.getElementById('pick'), bar = document.getElementById('bar');
const fill = document.getElementById('fill'), shown = document.getElementById('name');
let busy = false;
function over() { forget(); shut(); gate.hidden = true; upload.hidden = true; say(T.rescan, true); }
// typed: the code came from the field, so a wrong one is worth saying; one kept from an earlier visit is just dropped.
async function open(typed) {
  try {
    const answer = await ask('status');
    if (answer.ok) { gate.hidden = true; upload.hidden = false; say('', false); return; }
    if ((await answer.json()).error === 'code') {
      forget(); entry.value = ''; gate.hidden = false; upload.hidden = true;
      return say(typed ? T.wrongCode : '', typed);
    }
  } catch (e) {}
  over();
}
if (code) open(false); else gate.hidden = false;
gate.addEventListener('submit', (event) => {
  event.preventDefault();
  code = entry.value.replace(/\D/g, '');
  if (code.length !== 6) { code = ''; return say(T.wrongCode, true); }
  try { sessionStorage.setItem('car', code); } catch (e) {}
  open(true);
});
function ready(label) { busy = false; pick.classList.remove('off'); file.disabled = false; pick.lastChild.textContent = label; }
async function follow() {
  try {
    const answer = await ask('status');
    if (!answer.ok) return over();
    const status = await answer.json();
    if (status.state === 'installing' || status.state === 'receiving') { say(T.installing, false); return setTimeout(follow, 1000); }
    bar.hidden = true;
    if (sheetOpen) load();
    if (status.state === 'installed') say(T.done, false);
    else if (status.state === 'handed') say(T.handed, false);
    else say(status.detail || T.failed, true);
    ready(T.another);
  } catch (e) { over(); }
}
file.addEventListener('change', () => {
  const apk = file.files[0];
  if (!apk || busy) return;
  busy = true; pick.classList.add('off'); file.disabled = true;
  shown.textContent = apk.name; bar.hidden = false; fill.style.width = '0'; say(T.sending, false);
  const request = new XMLHttpRequest();
  request.open('POST', 'apk?name=' + encodeURIComponent(apk.name));
  request.upload.onprogress = (e) => { if (e.lengthComputable) fill.style.width = Math.round(e.loaded * 100 / e.total) + '%'; };
  request.onload = () => {
    file.value = '';
    if (request.status === 200) { fill.style.width = '100%'; say(T.installing, false); return follow(); }
    bar.hidden = true;
    if (request.status === 403 || request.status === 410 || request.status === 404) return over();
    say(request.status === 413 ? T.tooBig : T.failed, true);
    ready(T.choose);
  };
  request.onerror = () => { file.value = ''; over(); };
  request.setRequestHeader('Content-Type', 'application/octet-stream');
  request.setRequestHeader('X-Car-Code', code);
  request.send(apk);
});

// The apps on the car: a sheet over the page, a wall of flat square tiles under two tabs, and a bar for the tile picked.
const sheet = document.getElementById('sheet'), tiles = document.getElementById('tiles'), sheetSay = document.getElementById('sheetSay');
const sheetNone = document.getElementById('sheetNone'), tabMine = document.getElementById('tabMine'), tabAll = document.getElementById('tabAll');
const actions = document.getElementById('actions'), actName = document.getElementById('actName'), actAbout = document.getElementById('actAbout');
const actAsk = document.getElementById('actAsk'), actPassenger = document.getElementById('actPassenger');
const actCancel = document.getElementById('actCancel'), actRemove = document.getElementById('actRemove');
const TINTS = ['#00aba9', '#0050ef', '#60a917', '#fa6800', '#d80073', '#6a00ff', '#008a00', '#e51400', '#1ba1e2', '#825a2c', '#aa00ff', '#647687'];
const icons = {};
let apps = [], everything = false, picked = '', sure = false, working = false, sheetOpen = false;

// The same app has the same colour every time: it is worked out from its package's name.
function tint(name) { let h = 0; for (let i = 0; i < name.length; i++) h = (h * 31 + name.charCodeAt(i)) >>> 0; return TINTS[h % TINTS.length]; }
function named(text, app) { return text.split('{app}').join(app); }
function tell(text, bad) { sheetSay.textContent = text; sheetSay.className = bad ? 'bad' : ''; }
function chosen() { return apps.find((a) => a.p === picked); }

// An icon needs the code like everything else, so it is fetched and shown from memory rather than named to the picture.
async function picture(img, p) {
  try {
    if (!icons[p]) {
      const answer = await ask('icon?p=' + encodeURIComponent(p));
      if (!answer.ok) return;
      icons[p] = URL.createObjectURL(await answer.blob());
    }
    img.src = icons[p]; img.hidden = false;
  } catch (e) {}
}
function draw() {
  const mine = apps.filter((a) => !a.s);
  tabMine.textContent = T.apps.tabUser.replace('{n}', mine.length);
  tabAll.textContent = T.apps.tabAll.replace('{n}', apps.length);
  tabMine.classList.toggle('on', !everything); tabAll.classList.toggle('on', everything);
  const list = everything ? apps : mine;
  sheetNone.hidden = list.length > 0;
  tiles.textContent = '';
  for (const a of list) {
    const tile = document.createElement('button');
    tile.type = 'button'; tile.className = 'tile' + (a.p === picked ? ' sel' : ''); tile.dataset.p = a.p;
    tile.style.setProperty('--c', tint(a.p));
    const img = document.createElement('img'); img.alt = ''; img.hidden = true; tile.appendChild(img);
    if (a.n || a.s) {
      const flag = document.createElement('span'); flag.className = 'flag';
      flag.textContent = a.n ? T.apps.chipNew : T.apps.chipSystem; tile.appendChild(flag);
    }
    const name = document.createElement('span'); name.className = 'n'; name.textContent = a.l; tile.appendChild(name);
    tile.addEventListener('click', () => choose(a.p === picked ? '' : a.p));
    tiles.appendChild(tile);
    picture(img, a.p);
  }
}
function choose(p) {
  if (working) return;
  picked = p; sure = false;
  for (const tile of tiles.children) tile.classList.toggle('sel', tile.dataset.p === picked);
  const a = chosen();
  if (!a) { actions.hidden = true; return; }
  actName.textContent = a.l;
  // A version and a package's name read from left to right in every language.
  actAbout.textContent = '\u2066' + (a.v ? T.apps.version.replace('{v}', a.v) + '  \u00b7  ' : '') + a.p + '\u2069';
  actAsk.textContent = a.r ? '' : (a.o ? T.apps.own : T.apps.system);
  actPassenger.hidden = !a.r; actRemove.hidden = !a.r;
  actPassenger.textContent = T.apps.passenger; actRemove.textContent = T.apps.uninstall;
  actCancel.textContent = a.r ? T.apps.cancel : T.apps.close;
  actions.hidden = false;
}
async function load() {
  try {
    const answer = await ask('apps');
    if (!answer.ok) return over();
    apps = (await answer.json()).apps || [];
    if (!chosen()) { picked = ''; actions.hidden = true; }
    draw();
  } catch (e) { tell(T.failed, true); }
}
// What the car is asked to do with the app picked: one thing at a time, and what the car says is shown above the tiles.
async function change(path, a, button, doing, done) {
  working = true; actPassenger.disabled = actRemove.disabled = actCancel.disabled = true;
  button.textContent = doing;
  let said = T.failed, bad = true, gone = false;
  try {
    const answer = await ask(path + '?p=' + encodeURIComponent(a.p), { method: 'POST' });
    if (answer.status === 403 || answer.status === 410 || answer.status === 404) gone = true;
    else {
      const result = await answer.json();
      const good = done(result);
      if (good) { said = good; bad = false; } else if (result.detail) said = result.detail;
    }
  } catch (e) { gone = true; }
  working = false; actPassenger.disabled = actRemove.disabled = actCancel.disabled = false;
  if (gone) return over();
  choose('');
  tell(said, bad);
  await load();
}
actRemove.addEventListener('click', () => {
  const a = chosen();
  if (!a || !a.r || working) return;
  // Asked once more before anything is taken away: the first press only says what the second will do.
  if (!sure) { sure = true; actAsk.textContent = named(T.apps.uninstallAsk, a.l) + ' ' + T.apps.uninstallBody; return; }
  change('uninstall', a, actRemove, T.apps.uninstalling, (result) =>
    result.state === 'removed' ? named(T.apps.uninstalled, a.l) : result.state === 'handed' ? named(T.apps.uninstallHanded, a.l) : '');
});
actPassenger.addEventListener('click', () => {
  const a = chosen();
  if (!a || !a.r || working) return;
  change('passenger', a, actPassenger, T.apps.passengerWorking, (result) => result.state === 'enabled' ? named(T.apps.passengerDone, a.l) : '');
});
actCancel.addEventListener('click', () => choose(''));
tabMine.addEventListener('click', () => { if (working) return; everything = false; choose(''); draw(); });
tabAll.addEventListener('click', () => { if (working) return; everything = true; choose(''); draw(); });
function show() {
  if (sheetOpen) return;
  sheetOpen = true; sheet.hidden = false; document.body.style.overflow = 'hidden';
  tell(T.apps.loading, false);
  requestAnimationFrame(() => requestAnimationFrame(() => sheet.classList.add('open')));
  // The phone's Back button closes the sheet rather than leaving the page.
  try { history.pushState({ sheet: true }, ''); } catch (e) {}
  load().then(() => { if (sheetSay.textContent === T.apps.loading) tell('', false); });
}
function shut() {
  if (!sheetOpen) return;
  sheetOpen = false; working = false; picked = ''; sure = false; actions.hidden = true;
  sheet.classList.remove('open'); document.body.style.overflow = '';
  setTimeout(() => { if (!sheetOpen) sheet.hidden = true; }, 320);
}
function leave() { if (history.state && history.state.sheet) history.back(); else shut(); }
window.addEventListener('popstate', shut);
document.getElementById('appsOpen').addEventListener('click', show);
document.getElementById('sheetClose').addEventListener('click', leave);
"""
}
