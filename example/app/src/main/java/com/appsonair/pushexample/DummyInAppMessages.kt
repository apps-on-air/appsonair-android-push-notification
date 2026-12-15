package com.appsonair.pushexample

import org.json.JSONArray
import org.json.JSONObject

/**
 * Sample in-app messages, one per layout, shown with `AppPushService.Debug.showInAppMessage`.
 * They run as test previews: no console, no triggers, no analytics. Each is one entry of the
 * CDN's `inapp/{lang}.json` `messages` array, so they also show what a template looks like.
 */
object DummyInAppMessages {

    class Sample(val label: String, val json: String)

    val all: List<Sample> by lazy {
        listOf(
            Sample("Top banner", topBanner()),
            Sample("Bottom banner", bottomBanner()),
            Sample("Modal", modal()),
            Sample("Full screen", fullScreen()),
            Sample("Custom HTML (centred)", customHtml()),
            Sample("Multi-page carousel", carousel())
        )
    }

    // ---- shared page parts --------------------------------------------------------------------

    /** Light and dark colours follow `data-aoa-theme`, which the SDK sets before the first paint. */
    private const val CSS = """
        :root { --bg:#ffffff; --fg:#1d1d1f; --muted:#66666e; --accent:#5b4cf0; --line:rgba(127,127,127,.35); }
        [data-aoa-theme="dark"] { --bg:#1f1f25; --fg:#f2f2f6; --muted:#a3a3ad; --accent:#8b80ff; }
        * { box-sizing:border-box; }
        [hidden] { display:none !important; }
        body { margin:0; font-family:system-ui,-apple-system,Roboto,sans-serif; background:var(--bg); color:var(--fg); }
        h1 { font-size:20px; margin:0 0 6px; }
        p { font-size:15px; line-height:1.45; color:var(--muted); margin:0 0 14px; }
        .btn { display:block; width:100%; border:0; border-radius:12px; padding:12px 16px; margin-top:8px;
               font-size:16px; font-weight:600; background:var(--accent); color:#fff; font-family:inherit; }
        .btn.ghost { background:transparent; color:var(--fg); border:1px solid var(--line); }
        .x { position:absolute; top:8px; right:8px; width:32px; height:32px; border:0; border-radius:16px;
             background:transparent; color:var(--muted); font-size:22px; line-height:32px; }
    """

    /** Tells the SDK the page is ready; [firstPage] is counted as the first page view. */
    private fun rendered(firstPage: String) =
        "<script>window.addEventListener('load', function () { AppsOnAirIam.rendered(undefined, { page_id: '$firstPage' }); });</script>"

    private fun page(body: String, head: String = "", css: String = "", firstPage: String = "main") =
        "<!doctype html><html><head><meta charset=\"utf-8\">$head<style>$CSS$css</style></head><body>$body${rendered(firstPage)}</body></html>"

    private fun action(id: String, type: String, configure: JSONObject.() -> Unit = {}) =
        JSONObject().put("id", id).put("type", type).apply(configure)

    private fun message(id: String, layout: String, html: String, actions: List<JSONObject>, style: JSONObject? = null) =
        JSONObject().put("id", id).put("layout", layout).put("html", html).put("actions", JSONArray(actions))
            .apply { if (style != null) put("style", style) }
            .toString()

    // ---- samples ------------------------------------------------------------------------------

    /** Slides down from the top, leaves the app usable, closes itself after 8 s or on swipe up. */
    private fun topBanner() = message(
        "demo-top-banner", "BANNER_TOP",
        page(
            """
            <div class="row">
              <div class="icon">🚚</div>
              <div class="text"><b>Free delivery today</b><span>On every order over ₹499.</span></div>
              <button class="cta" data-aoa-action="shop">Shop</button>
            </div>
            """,
            css = """
                .row { display:flex; align-items:center; gap:12px; padding:14px 16px; }
                .icon { font-size:28px; }
                .text { flex:1; display:flex; flex-direction:column; font-size:15px; }
                .text span { color:var(--muted); font-size:13px; margin-top:2px; }
                .cta { border:0; border-radius:10px; padding:9px 14px; font-weight:600; background:var(--accent); color:#fff; }
            """
        ),
        listOf(action("shop", "OPEN_URL") { put("url", "https://www.appsonair.com"); put("target", "BROWSER") }),
        JSONObject().put("auto_dismiss_seconds", 8)
    )

    /** Bottom banner with a custom action: its name and data reach the app's click listener. */
    private fun bottomBanner() = message(
        "demo-bottom-banner", "BANNER_BOTTOM",
        page(
            """
            <div class="row">
              <div class="icon">🎁</div>
              <div class="text"><b>You earned 50 coins</b><span>Swipe down to dismiss.</span></div>
              <button class="cta" data-aoa-action="claim">Claim</button>
            </div>
            """,
            css = """
                .row { display:flex; align-items:center; gap:12px; padding:14px 16px; }
                .icon { font-size:28px; }
                .text { flex:1; display:flex; flex-direction:column; font-size:15px; }
                .text span { color:var(--muted); font-size:13px; margin-top:2px; }
                .cta { border:0; border-radius:10px; padding:9px 14px; font-weight:600; background:var(--accent); color:#fff; }
            """
        ),
        listOf(action("claim", "CUSTOM") {
            put("name", "claim_reward")
            put("data", JSONObject().put("coins", 50).put("source", "demo"))
        })
    )

    /**
     * Centred card over a dim backdrop. Scales its own text by `font_scale`, so it declares the
     * `aoa-font-scale` tag and Android leaves `textZoom` at 100 (text is scaled once).
     */
    private fun modal() = message(
        "demo-modal", "MODAL",
        page(
            """
            <div style="position:relative; padding:24px 20px 20px; text-align:center">
              <button class="x" data-aoa-action="close" aria-label="Close">×</button>
              <div style="font-size:44px">🔔</div>
              <h1>Never miss an update</h1>
              <p>Turn on notifications to hear about new releases and offers first.</p>
              <button class="btn" data-aoa-action="notify">Turn on notifications</button>
              <button class="btn ghost" data-aoa-action="later">Maybe later</button>
            </div>
            <script>document.documentElement.style.fontSize = (16 * AppsOnAirIam.init.font_scale) + 'px';</script>
            """,
            head = "<meta name=\"aoa-font-scale\" content=\"page\">",
            css = "h1 { font-size:1.3rem; } p, .btn { font-size:1rem; }"
        ),
        listOf(
            action("close", "CLOSE"),
            action("notify", "PUSH_PROMPT"),
            action("later", "CLOSE")
        )
    )

    /** Covers the screen; pads itself by the safe area the SDK sends. */
    private fun fullScreen() = message(
        "demo-full-screen", "FULL_SCREEN",
        page(
            """
            <div id="root" class="full">
              <button class="x" id="x" data-aoa-action="close" aria-label="Close">×</button>
              <div class="hero">✨</div>
              <h1>What's new in 2.0</h1>
              <p>Dark mode, faster search and offline lists. Take a look at everything that changed.</p>
              <div class="spacer"></div>
              <button class="btn" data-aoa-action="read">Read the release notes</button>
              <button class="btn ghost" data-aoa-action="close">Not now</button>
            </div>
            <script>
              function pad(s) {
                var r = document.getElementById('root');
                r.style.paddingTop = (s.top + 24) + 'px';
                r.style.paddingBottom = (s.bottom + 20) + 'px';
                document.getElementById('x').style.top = (s.top + 8) + 'px';
              }
              pad(AppsOnAirIam.init.safe_area);
              AppsOnAirIam.on('insets', function (p) { pad(p.safe_area); });
            </script>
            """,
            css = """
                html, body { height:100%; }
                .full { position:relative; min-height:100%; display:flex; flex-direction:column; padding:24px; text-align:center;
                        background:linear-gradient(180deg, rgba(91,76,240,.18), transparent 60%), var(--bg); }
                .hero { font-size:72px; margin:48px 0 12px; }
                h1 { font-size:26px; }
                .spacer { flex:1; }
            """
        ),
        listOf(
            action("close", "CLOSE"),
            action("read", "OPEN_URL") { put("url", "https://www.appsonair.com"); put("target", "IN_APP") }
        )
    )

    /** Custom HTML with no style: shows as a centred card and closes on a tap outside it. */
    private fun customHtml() = message(
        "demo-custom-html", "HTML",
        page(
            """
            <div style="padding:22px 20px">
              <h1>Rate your experience</h1>
              <p>Tap outside this card to close it.</p>
              <div class="stars">
                <button data-aoa-action="rate">★</button><button data-aoa-action="rate">★</button><button data-aoa-action="rate">★</button><button data-aoa-action="rate">★</button><button data-aoa-action="rate">★</button>
              </div>
            </div>
            """,
            css = """
                .stars { display:flex; justify-content:center; gap:6px; }
                .stars button { border:0; background:transparent; font-size:34px; color:#f5b301; padding:4px; }
            """
        ),
        listOf(action("rate", "CUSTOM") { put("name", "rated"); put("data", JSONObject().put("screen", "demo")) })
    )

    /** Three pages: swipe, or the NEXT_PAGE and GO_TO_PAGE actions, move between them; each page view is reported. */
    private fun carousel() = message(
        "demo-carousel", "MODAL",
        page(
            """
            <div style="position:relative; padding:24px 20px 18px; text-align:center">
              <button class="x" data-aoa-action="close" aria-label="Close">×</button>
              <section data-page="p1"><div class="art">📦</div><h1>Track every order</h1><p>Live updates from checkout to doorstep.</p></section>
              <section data-page="p2" hidden><div class="art">💳</div><h1>Pay your way</h1><p>Cards, UPI and wallets, all in one place.</p></section>
              <section data-page="p3" hidden><div class="art">🎉</div><h1>You're all set</h1><p>Enjoy shopping with us.</p></section>
              <div class="dots"><i></i><i></i><i></i></div>
              <button class="btn" id="next" data-aoa-action="next">Next</button>
              <button class="btn ghost" id="restart" data-aoa-action="restart" hidden>Start over</button>
            </div>
            <script>
              var order = ['p1', 'p2', 'p3'], current = 'p1';
              function show(id, first) {
                current = id;
                document.querySelectorAll('section').forEach(function (s) { s.hidden = s.dataset.page !== id; });
                document.querySelectorAll('.dots i').forEach(function (d, i) { d.className = order[i] === id ? 'on' : ''; });
                var last = id === 'p3';
                document.getElementById('next').textContent = last ? 'Done' : 'Next';
                document.getElementById('next').setAttribute('data-aoa-action', last ? 'done' : 'next');
                document.getElementById('restart').hidden = !last;
                if (first) return; // rendered() reports the first page
                AppsOnAirIam.pageView(id);
                AppsOnAirIam.resize();
              }
              AppsOnAirIam.on('go_to_page', function (p) {
                if (p.page_id) return show(p.page_id);
                if (p.next) show(order[Math.min(order.indexOf(current) + 1, order.length - 1)]);
              });
              // Swipe left for the next page, right for the previous one. The SDK leaves
              // horizontal swipes on a card to the page. A swipe fires the same actions as the
              // buttons, so the app's click listener hears it and the SDK moves the page.
              var sx = null, sy = 0;
              document.addEventListener('touchstart', function (e) {
                var t = e.touches[0]; sx = t.clientX; sy = t.clientY;
              }, { passive: true });
              document.addEventListener('touchend', function (e) {
                if (sx === null) return;
                var t = e.changedTouches[0], dx = t.clientX - sx, dy = t.clientY - sy;
                sx = null;
                if (Math.abs(dx) < 40 || Math.abs(dx) < Math.abs(dy)) return; // a tap or a vertical move
                var i = order.indexOf(current);
                if (dx < 0 && i < order.length - 1) AppsOnAirIam.click('next');
                if (dx > 0 && i > 0) AppsOnAirIam.click('back_' + order[i - 1]);
              });
              show('p1', true);
            </script>
            """,
            firstPage = "p1",
            css = """
                .art { font-size:52px; margin-bottom:6px; }
                .dots { display:flex; justify-content:center; gap:6px; margin:4px 0 6px; }
                .dots i { width:7px; height:7px; border-radius:4px; background:var(--line); }
                .dots i.on { background:var(--accent); width:18px; }
            """
        ),
        listOf(
            action("close", "CLOSE"),
            action("next", "NEXT_PAGE") { put("close", false) },
            action("restart", "GO_TO_PAGE") { put("page_id", "p1"); put("close", false) },
            action("back_p1", "GO_TO_PAGE") { put("page_id", "p1"); put("close", false) },
            action("back_p2", "GO_TO_PAGE") { put("page_id", "p2"); put("close", false) },
            action("done", "CLOSE")
        )
    )
}
