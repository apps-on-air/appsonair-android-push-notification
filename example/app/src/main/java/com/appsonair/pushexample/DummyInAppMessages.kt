package com.appsonair.pushexample

import android.content.Context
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
            Sample("Multi-page carousel", carousel()),
            Sample("Long content (scrolls)", longContent())
        )
    }

    /** Full-screen custom HTML that explains notifications, then asks for the permission (PUSH_PROMPT). */
    fun pushPermission(context: Context) = Sample(
        "Push permission",
        message(
            "demo-push-permission", "HTML",
            context.assets.open("iam/push-prompt.html").bufferedReader().use { it.readText() },
            listOf(action("push", "PUSH_PROMPT")),
            JSONObject().put("display_position", "FULL")
        )
    )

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

    /**
     * Covers the screen and pads itself by the safe area the SDK sends. The release notes are
     * longer than the screen, so the page scrolls; the close button and the actions are
     * `position:sticky`, so they stay on screen, clear of the status and navigation bars.
     */
    private fun fullScreen() = message(
        "demo-full-screen", "FULL_SCREEN",
        page(
            """
            <div class="full">
              <header id="top"><button class="x" data-aoa-action="close" aria-label="Close">×</button></header>
              <main id="main">
                <div class="hero">✨</div>
                <h1>What's new in 2.0</h1>
                <p>Dark mode, faster search and offline lists. Here is everything that changed.</p>
                <ul id="notes"></ul>
              </main>
              <footer id="bottom">
                <button class="btn" data-aoa-action="read">Read the release notes</button>
                <button class="btn ghost" data-aoa-action="close">Not now</button>
              </footer>
            </div>
            <script>
              var notes = ['Dark mode across every screen', 'Search is up to 3x faster', 'Lists work offline',
                'Pin favourite lists to the top', 'Share a list with a link', 'Reorder items by dragging',
                'Due dates and reminders', 'Widgets for the home screen', 'Larger text that follows the system',
                'Better TalkBack labels', 'Undo for deletes', 'Export lists as CSV', 'Faster start-up',
                'Fewer battery wake-ups', 'Sync conflicts resolved for you', 'New onboarding',
                'Tablet layout with two panes', 'Keyboard shortcuts', 'Smaller download', 'Many bug fixes'];
              var ul = document.getElementById('notes');
              notes.forEach(function (n) { var li = document.createElement('li'); li.textContent = n; ul.appendChild(li); });
              function pad(s) {
                document.getElementById('top').style.paddingTop = s.top + 'px';
                document.getElementById('bottom').style.paddingBottom = (s.bottom + 20) + 'px';
                ['top', 'main', 'bottom'].forEach(function (id) {
                  var e = document.getElementById(id);
                  e.style.paddingLeft = (s.left + 24) + 'px';
                  e.style.paddingRight = (s.right + 24) + 'px';
                });
              }
              pad(AppsOnAirIam.init.safe_area);
              AppsOnAirIam.on('insets', function (p) { pad(p.safe_area); });
            </script>
            """,
            css = """
                html, body { height:100%; }
                .full { min-height:100%; display:flex; flex-direction:column; text-align:center;
                        background:linear-gradient(180deg, rgba(91,76,240,.18), transparent 400px), var(--bg); }
                header { position:sticky; top:0; z-index:1; height:auto; display:flex; justify-content:flex-end;
                         background:var(--bg); }
                header .x { position:static; margin:8px -12px 0 0; }
                main { flex:1; }
                .hero { font-size:72px; margin:16px 0 12px; }
                h1 { font-size:26px; }
                ul { text-align:left; margin:0; padding:0 0 12px 20px; }
                li { font-size:15px; line-height:1.45; color:var(--muted); margin-bottom:10px; }
                footer { position:sticky; bottom:0; background:var(--bg); padding-top:8px; border-top:1px solid var(--line); }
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

    /**
     * More content than fits: the card stops at its maximum height (85% of the screen for a modal)
     * and the page scrolls inside it. The header and buttons are `position:sticky`, so they stay put
     * while the terms scroll between them and the page still reports its full height.
     */
    private fun longContent() = message(
        "demo-long-content", "MODAL",
        page(
            """
            <header>
              <h1>Terms of the summer offer</h1>
              <button class="x" data-aoa-action="close" aria-label="Close">×</button>
            </header>
            <ol id="terms"></ol>
            <footer>
              <button class="btn" data-aoa-action="accept">I agree</button>
              <button class="btn ghost" data-aoa-action="close">Not now</button>
            </footer>
            <script>
              var terms = document.getElementById('terms');
              for (var i = 1; i <= 30; i++) {
                var li = document.createElement('li');
                li.textContent = 'Term ' + i + ': the offer applies to orders placed between 1 June and 31 August, once per account.';
                terms.appendChild(li);
              }
            </script>
            """,
            css = """
                header { position:sticky; top:0; z-index:1; background:var(--bg); padding:20px 48px 12px 20px;
                         border-bottom:1px solid var(--line); }
                header h1 { margin:0; }
                ol { margin:0; padding:12px 20px 12px 40px; }
                li { font-size:15px; line-height:1.45; color:var(--muted); margin-bottom:10px; }
                footer { position:sticky; bottom:0; background:var(--bg); padding:8px 20px 20px;
                         border-top:1px solid var(--line); }
            """
        ),
        listOf(
            action("close", "CLOSE"),
            action("accept", "CUSTOM") { put("name", "terms_accepted") }
        )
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
