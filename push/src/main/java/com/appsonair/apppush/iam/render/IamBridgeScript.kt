package com.appsonair.apppush.iam.render

import org.json.JSONObject

/**
 * The bootstrap that defines `window.AppsOnAirIam` (§5.3, §11 of the SDK scope). Inserted as the
 * first child of `<head>`, so it runs before any page script.
 *
 * - One channel: every helper sends an envelope through the native `AppsOnAirIamNative.postMessage`.
 * - The object is frozen and non-configurable, so page scripts can't replace the channel.
 * - `init` is embedded here and delivered at DOMContentLoaded, so the page never calls
 *   `rendered()` before it has its init values (no race with a native call after page load).
 * - `data-aoa-action` and `data-onesignal-unique-label` elements are wired to `click()`; one tap
 *   sends one action even if the page's own handler also calls the API.
 * - Fields marked `data-aoa-input="<name>"` are sent with the tap, for the app's click listener only.
 * - `window.OneSignalIamApi` maps OneSignal HTML messages onto the same channel. URLs and data
 *   passed by the page are ignored: the message's `actions[]` decides (M7). `tagUser` is a no-op (M21).
 */
internal object IamBridgeScript {

    /** Name of the native object the WebView exposes. */
    const val NATIVE_NAME = "AppsOnAirIamNative"

    private const val MAX_INPUTS = BridgeProtocol.MAX_INPUTS
    private const val MAX_INPUT_NAME_CHARS = BridgeProtocol.MAX_INPUT_NAME_CHARS
    private const val MAX_INPUT_CHARS = BridgeProtocol.MAX_INPUT_CHARS

    fun build(init: JSONObject): String {
        // "</" inside an inline script would end it early.
        val initJson = init.toString().replace("</", "<\\/")
        return TEMPLATE.replace("__AOA_INIT__", initJson)
    }

    /**
     * Focuses the first visible heading or, in a page without one, the first visible text or
     * button, with no focus ring. A page that already focused something keeps its choice.
     */
    val FOCUS_TITLE = """
(function () {
  var active = document.activeElement;
  if (active && active !== document.body && active !== document.documentElement) return;
  function visible(e) {
    return e.getClientRects().length > 0 && getComputedStyle(e).visibility !== 'hidden' && !e.closest('[aria-hidden="true"]');
  }
  function hasText(e) {
    if (/^(SCRIPT|STYLE)$/.test(e.tagName)) return false;
    if (e.matches('button,a[href],input,img[alt]:not([alt=""])')) return true;
    return Array.prototype.some.call(e.childNodes, function (n) { return n.nodeType === 3 && /[^\s]/.test(n.data); });
  }
  function first(selector, test) {
    return Array.prototype.filter.call(document.body.querySelectorAll(selector), function (e) { return visible(e) && test(e); })[0];
  }
  var start = first('h1,h2,h3,h4,h5,h6,[role="heading"]', function (e) { return e.textContent.trim() || e.getAttribute('aria-label'); }) ||
    first('*', hasText);
  if (!start) return;
  if (start.tabIndex < 0) {
    start.setAttribute('tabindex', '-1');
    start.style.outline = 'none';
  }
  start.focus({ preventScroll: true });
})();
""".trim()

    private val TEMPLATE = """
(function () {
  'use strict';
  if (window.AppsOnAirIam) return;
  var nativeBridge = window.$NATIVE_NAME;
  var INIT = __AOA_INIT__;
  var seq = 0, handlers = {}, currentPage = null;

  function send(type, payload) {
    if (!nativeBridge) return;
    try {
      nativeBridge.postMessage(JSON.stringify({ v: 1, id: 'j-' + (++seq), type: type, ts: Date.now(), payload: payload || {} }));
    } catch (e) {}
  }
  // Content height, not scrollHeight: the WebView is laid out at the card's maximum size, and
  // scrollHeight is never smaller than the viewport, so the card would never shrink to fit.
  function docHeight() {
    var d = document.documentElement, b = document.body, h = d ? d.getBoundingClientRect().height : 0;
    if (b) {
      var cs = window.getComputedStyle ? getComputedStyle(b) : null;
      var margins = cs ? (parseFloat(cs.marginTop) || 0) + (parseFloat(cs.marginBottom) || 0) : 0;
      h = Math.max(h, b.getBoundingClientRect().height + margins);
    }
    return Math.ceil(h);
  }
  // A small page can finish loading before its WebView has a size (0x0): a page that fills the
  // screen then measures 0, and text wraps at no width. Measure once there is one; the SDK's
  // render timeout still ends the wait.
  function whenSized(fn) {
    if (window.innerWidth > 0 && window.innerHeight > 0) fn();
    else setTimeout(function () { whenSized(fn); }, 16);
  }
  function sendHeight(type, height, p) {
    whenSized(function () {
      p.height = typeof height === 'number' && height > 0 ? height : docHeight();
      send(type, p);
    });
  }
  function emit(type, payload) {
    var list = handlers[type];
    if (!list) return;
    for (var i = 0; i < list.length; i++) {
      try { list[i](payload); } catch (e) { send('log', { level: 'error', message: String(e && e.message || e) }); }
    }
  }
  function applyTheme(theme) {
    var h = document.documentElement;
    if (!h || (theme !== 'light' && theme !== 'dark')) return;
    h.setAttribute('data-aoa-theme', theme);
    // Only a page that handles themes itself follows dark (see IamHtmlDocument).
    var scheme = document.querySelector('meta[name="color-scheme"]');
    if (!scheme || scheme.content !== 'light') h.style.colorScheme = theme;
  }
  // The safe area as CSS variables on <html>, kept current, so a page can pad without a script:
  // right: calc(var(--aoa-safe-right) + 8px). In px; 0 outside full screen.
  function applySafeArea(sa) {
    var h = document.documentElement;
    if (!h || !sa || typeof sa !== 'object') return;
    var sides = ['top', 'right', 'bottom', 'left'];
    for (var i = 0; i < sides.length; i++) {
      var v = sa[sides[i]];
      h.style.setProperty('--aoa-safe-' + sides[i], (typeof v === 'number' && v > 0 ? v : 0) + 'px');
    }
  }
  function str(v) { return typeof v === 'string' && v.length > 0 ? v : null; }
  // What the user filled in, by the name in data-aoa-input. Only fields the page marks are read,
  // never passwords or files. Capped so a long text can't push the tap over the bridge's size limit.
  function inputs() {
    var fields = document.querySelectorAll('input[data-aoa-input],textarea[data-aoa-input],select[data-aoa-input]');
    var values = {}, count = 0, room = $MAX_INPUT_CHARS;
    for (var i = 0; i < fields.length && count < $MAX_INPUTS && room > 0; i++) {
      var f = fields[i], name = str(f.getAttribute('data-aoa-input')), kind = String(f.type).toLowerCase();
      if (!name || name.length > $MAX_INPUT_NAME_CHARS || kind === 'password' || kind === 'file') continue;
      if ((kind === 'checkbox' || kind === 'radio') && !f.checked) continue;
      var value = String(f.value).slice(0, room);
      if (!value.trim() || Object.prototype.hasOwnProperty.call(values, name)) continue;
      values[name] = value;
      room -= value.length;
      count++;
    }
    return values;
  }

  var api = {
    bridgeVersion: 1,
    init: INIT,
    postMessage: function (envelope) {
      if (envelope && typeof envelope === 'object' && typeof envelope.type === 'string') send(envelope.type, envelope.payload);
    },
    click: function (actionId) {
      var id = str(actionId);
      if (id) send('action', { action_id: id, page_id: currentPage, inputs: inputs() });
    },
    close: function () { send('close', { reason: 'CLOSE_BUTTON' }); },
    goToPage: function (pageId) { var id = str(pageId); if (id) emit('go_to_page', { page_id: id }); },
    rendered: function (height, extra) {
      var p = {};
      if (extra && typeof extra === 'object') {
        if (str(extra.page_id)) { p.page_id = extra.page_id; currentPage = extra.page_id; }
        if (extra.pages) p.pages = extra.pages;
        if (extra.features) p.features = extra.features;
      }
      sendHeight('rendered', height, p);
    },
    resize: function (height) { sendHeight('resize', height, {}); },
    pageView: function (pageId) { var id = str(pageId); if (id) { currentPage = id; send('page_view', { page_id: id }); } },
    error: function (message, fatal) { send('error', { message: String(message), fatal: !!fatal }); },
    log: function (level, message) { send('log', { level: String(level), message: String(message) }); },
    on: function (type, fn) {
      if (typeof type !== 'string' || typeof fn !== 'function') return;
      (handlers[type] = handlers[type] || []).push(fn);
    },
    _receive: function (json) {
      var m;
      try { m = JSON.parse(json); } catch (e) { return; }
      if (!m || m.v !== 1 || typeof m.type !== 'string') return;
      var payload = m.payload || {};
      if (m.type === 'theme') applyTheme(payload.theme);
      if (m.type === 'insets') applySafeArea(payload.safe_area);
      if (m.type === 'go_to_page' && str(payload.page_id)) currentPage = payload.page_id;
      emit(m.type, payload);
    }
  };
  Object.freeze(api);
  Object.freeze(INIT);
  Object.defineProperty(window, 'AppsOnAirIam', { value: api, writable: false, configurable: false });

  applyTheme(INIT.theme);
  applySafeArea(INIT.safe_area);

  // One action per tap: auto-wired elements and the page's own API calls share a mark on the event.
  function labelOf(target) {
    var el = target && target.closest ? target.closest('[data-aoa-action],[data-onesignal-unique-label]') : null;
    if (!el) return null;
    return str(el.getAttribute('data-aoa-action')) || str(el.getAttribute('data-onesignal-unique-label'));
  }
  function clickOnce(event, id) {
    if (!id) return;
    if (event) { if (event.__aoaHandled) return; try { event.__aoaHandled = true; } catch (e) {} }
    api.click(id);
  }
  document.addEventListener('click', function (event) {
    var id = labelOf(event.target);
    if (!id) return;
    event.preventDefault();
    clickOnce(event, id);
  }, true);

  var oneSignal = {
    trackClick: function (event) { clickOnce(event, labelOf(event && (event.currentTarget || event.target))); },
    close: function () { api.close(); },
    openUrl: function (event) { oneSignal.trackClick(event); },
    triggerPushPrompt: function (event) { oneSignal.trackClick(event); },
    triggerLocationPrompt: function (event) { oneSignal.trackClick(event); },
    addClickName: function (event, name) { clickOnce(event, str(name)); },
    tagUser: function () { send('log', { level: 'warn', message: 'OneSignalIamApi.tagUser is not supported' }); }
  };
  Object.freeze(oneSignal);
  if (!window.OneSignalIamApi) {
    Object.defineProperty(window, 'OneSignalIamApi', { value: oneSignal, writable: false, configurable: false });
  }

  function deliverInit() { emit('init', INIT); }
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', deliverInit);
  else deliverInit();
})();
""".trimIndent()
}
