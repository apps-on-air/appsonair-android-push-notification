package com.appsonair.apppush.iam

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

/** A3 in IamController: when the files are refreshed, from where, and what the snapshot holds. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class IamCdnRefreshTest {

    private companion object {
        const val APP = "app-1"
        const val CDN1 = "cdn1.appsonair.com"
        const val CDN2 = "cdn2.appsonair.com"
        const val SEGMENTS = """{"v":1,"segments":[]}"""
        fun messages(lang: String) = """{"v":1,"language":"$lang","messages":[]}"""
    }

    private lateinit var context: Context
    private val cdn = FakeCdn()
    private var now = 10_000_000L
    private var language = "en"
    private var consent = true

    /** Scheduled retries, as (delay, task); run by the test. */
    private val scheduled = mutableListOf<Pair<Long, Runnable>>()

    /** When non-null, downloads wait here until the test runs them: a fetch "in flight". */
    private var pendingIo: MutableList<Runnable>? = null

    private val snapshotChanges = mutableListOf<IamSnapshot>()

    private fun response(enabled: Boolean, domains: List<String> = listOf(CDN1, CDN2)) = JSONObject()
        .put("isInAppMessagingEnabled", enabled)
        .put("isPushEnabled", true)
        .put("cdnDomains", JSONArray(domains))
        .put("sessionCount", 1)
        .put("sessionTotalTime", 10)
        .put("isTestDevice", false)
        .put("specificPeopleMessageIds", JSONArray())

    private fun serve(host: String, vararg languages: String) {
        cdn.put(host, "$APP/segment/segments.json", FakeCdn.File(SEGMENTS, etag = "\"s\""))
        languages.forEach { cdn.put(host, "$APP/inapp/$it.json", FakeCdn.File(messages(it), etag = "\"m-$it\"")) }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        IamConfigStore.dir(context).deleteRecursively()
        IamController.resetForTests()
        IamController.executor = Executor { it.run() }
        IamController.ioExecutor = Executor { task -> pendingIo?.add(task) ?: task.run() }
        IamController.clock = { now }
        IamController.transport = cdn
        IamController.scheduler = { delay, task -> scheduled += delay to task }
        IamController.languageProvider = { language }
        IamController.consentProvider = { consent }
    }

    @After
    fun tearDown() {
        IamController.resetForTests()
        IamController.transport = null
    }

    private fun start() {
        IamController.start(context, APP)
        IamController.addSnapshotListener { _, current -> snapshotChanges += current }
    }

    private val snapshot get() = IamController.snapshot

    // MARK: - First launch and cold start

    @Test
    fun firstLaunch_fetchesNothing_untilTheBackendSendsCdnDomains() {
        serve(CDN1, "en")

        start()

        assertTrue(cdn.requests.isEmpty())
        assertNull(snapshot.segments)
        assertFalse(snapshot.config.isIAMEnabled)

        IamController.onSubscriptionResponse(response(true))

        assertTrue(cdn.requests.isNotEmpty())
        assertTrue(cdn.requests.all { it.contains(CDN1) })
        assertNotNull(snapshot.messages)
    }

    @Test
    fun enabledResponseWithNoUsableDomain_fetchesNothing() {
        serve(CDN1, "en")
        start()

        IamController.onSubscriptionResponse(response(true, domains = listOf("https://cdn1.appsonair.com", "")))

        assertTrue(IamController.config.isIAMEnabled)
        assertTrue(cdn.requests.isEmpty())
        assertTrue(scheduled.isEmpty())
    }

    @Test
    fun domainWithAPathPrefix_fetchesTheFilesUnderThatPath() {
        cdn.put(CDN1, "app-details/$APP/segment/segments.json", FakeCdn.File(SEGMENTS, etag = "\"s\""))
        cdn.put(CDN1, "app-details/$APP/inapp/en.json", FakeCdn.File(messages("en"), etag = "\"m-en\""))
        start()

        IamController.onSubscriptionResponse(response(true, domains = listOf("$CDN1/app-details/")))

        assertEquals(listOf("$CDN1/app-details"), IamController.config.cdnDomains)
        assertTrue(cdn.requests.all { it.contains("$CDN1/app-details/$APP/") })
        assertNotNull(snapshot.segments)
        assertNotNull(snapshot.messages)
    }

    @Test
    fun coldStart_loadsSavedFilesWithoutAnyRequest() {
        serve(CDN1, "en")
        start()
        IamController.onSubscriptionResponse(response(true))
        val saved = snapshot

        IamController.resetForTests()
        IamController.executor = Executor { it.run() }
        cdn.requests.clear()
        start()

        assertTrue(cdn.requests.isEmpty())
        assertTrue(snapshot.config.isIAMEnabled)
        assertEquals(saved.segments!!.meta, snapshot.segments!!.meta)
        assertEquals(saved.messages!!.meta, snapshot.messages!!.meta)
    }

    // MARK: - Subscription response

    @Test
    fun enabledResponse_refreshesBothFilesFromTheListedCdns() {
        serve(CDN1, "en")
        start()
        cdn.requests.clear()

        IamController.onSubscriptionResponse(response(true))

        assertTrue(cdn.requests.all { it.contains(CDN1) })
        assertNotNull(snapshot.segments)
        assertNotNull(snapshot.messages)
        assertTrue(snapshot.isFresh(now))
        assertEquals(2, snapshotChanges.size)
    }

    @Test
    fun disabledResponse_fetchesNothing() {
        serve(CDN1, "en")
        start()
        cdn.requests.clear()

        IamController.onSubscriptionResponse(response(false))

        assertTrue(cdn.requests.isEmpty())
    }

    @Test
    fun sessionStartResponse_appliesTheSameConfig() {
        serve(CDN1, "en")
        start()
        IamController.onSessionResponse(response(true).put("sessionId", "s2"))

        assertTrue(IamController.config.isIAMEnabled)
        assertEquals(listOf(CDN1, CDN2), IamController.config.cdnDomains)
        assertNotNull(snapshot.messages)

        IamController.onSessionResponse(response(false).put("sessionId", "s3"))
        assertFalse(IamController.config.isIAMEnabled)
    }

    @Test
    fun responseWithoutConfig_keepsTheSavedConfig() {
        serve(CDN1, "en")
        start()
        IamController.onSubscriptionResponse(response(true))
        val saved = IamController.config
        cdn.requests.clear()

        // The backend could not build the config: only the session id comes back (§8.3).
        IamController.onSessionResponse(JSONObject().put("sessionId", "s2"))

        assertEquals(saved, IamController.config)
        assertTrue(cdn.requests.isEmpty())
    }

    @Test
    fun noConsent_fetchesNothing() {
        consent = false
        start()
        IamController.onSubscriptionResponse(response(true))

        assertTrue(cdn.requests.isEmpty())
    }

    @Test
    fun consentGiven_startsTheRefresh() {
        consent = false
        serve(CDN1, "en")
        start()
        IamController.onSubscriptionResponse(response(true))

        consent = true
        IamController.onConsentChanged(true)

        assertNotNull(snapshot.messages)
    }

    // MARK: - Language

    @Test
    fun missingLanguageFile_fallsBackThroughTheChain() {
        language = "pt-BR"
        serve(CDN1, "en")
        start()

        IamController.onSubscriptionResponse(response(true))

        assertEquals("en", snapshot.messagesLanguage)
        assertTrue(cdn.requests.contains("HEAD $CDN1/$APP/inapp/pt-br.json"))
        assertTrue(cdn.requests.contains("HEAD $CDN1/$APP/inapp/pt.json"))
    }

    @Test
    fun cdnDownForALanguage_doesNotFallBack() {
        language = "es"
        serve(CDN1, "es", "en")
        cdn.unreachable += CDN1
        cdn.unreachable += CDN2
        start()
        cdn.requests.clear() // the first-launch prefetch on the default CDN

        IamController.onSubscriptionResponse(response(true))

        // A timeout is not "missing": showing English to a Spanish user would be wrong.
        assertNull(snapshot.messages)
        assertFalse(cdn.requests.any { it.contains("inapp/en.json") })
    }

    @Test
    fun languageChange_refreshesTheMessagesFile() {
        serve(CDN1, "en", "es")
        start()
        IamController.onSubscriptionResponse(response(true))
        cdn.requests.clear()

        language = "es"
        IamController.onLanguageChanged("es")

        assertEquals("es", snapshot.messagesLanguage)
        assertEquals(listOf("HEAD $CDN1/$APP/inapp/es.json", "GET $CDN1/$APP/inapp/es.json"), cdn.requests)
    }

    /** What the display side is told, with the messages language held at that moment. */
    private val languageEvents = mutableListOf<String>()

    private fun startInEnglish() {
        serve(CDN1, "en", "es", "ar")
        start()
        IamController.onSubscriptionResponse(response(true))
        IamController.languageListener = object : IamLanguageListener {
            override fun onLanguageChanging(change: Int) { languageEvents += "changing $change" }
            override fun onLanguageSettled(change: Int) { languageEvents += "settled $change ${snapshot.messagesLanguage}" }
        }
    }

    private fun changeLanguage(to: String) { language = to; IamController.onLanguageChanged(to) }

    @Test
    fun languageChange_settlesOnlyOnceTheNewFileIsHeld() {
        startInEnglish()
        val io = mutableListOf<Runnable>().also { pendingIo = it }

        changeLanguage("es")
        assertEquals(listOf("changing 1"), languageEvents)

        // Changed again while the first download runs: only the last one counts.
        changeLanguage("ar")
        io.removeAt(0).run()
        assertEquals(listOf("changing 1", "changing 2"), languageEvents)
        io.removeAt(0).run()
        assertEquals(listOf("changing 1", "changing 2", "settled 2 ar"), languageEvents)
    }

    @Test
    fun languageChange_settlesWhenTheCdnIsDown_orNothingMayBeFetched_andTheSameLanguageIsNoChange() {
        startInEnglish()
        changeLanguage("en")
        assertTrue(languageEvents.isEmpty())

        cdn.unreachable += CDN1
        cdn.unreachable += CDN2
        changeLanguage("es")
        assertEquals("changing 1", languageEvents[0])
        assertTrue(languageEvents[1].startsWith("settled 1"))

        consent = false
        changeLanguage("ar")
        assertEquals(4, languageEvents.size)
        assertTrue(languageEvents[3].startsWith("settled 2"))
    }

    // MARK: - Failure and retry

    @Test
    fun totalFailure_keepsTheSavedCopy_andRetriesAt5_15_45sThenStops() {
        serve(CDN1, "en")
        start()
        IamController.onSubscriptionResponse(response(true))
        val saved = snapshot.messages!!.meta
        cdn.unreachable += CDN1
        cdn.unreachable += CDN2

        IamController.onSubscriptionResponse(response(true))
        assertEquals(saved, snapshot.messages!!.meta)

        // Both files failed: two retries scheduled from the session's three.
        assertEquals(listOf(5_000L, 15_000L), scheduled.map { it.first })
        scheduled.removeAt(0).second.run()
        assertEquals(listOf(15_000L, 45_000L), scheduled.map { it.first })
        scheduled.toList().forEach { it.second.run() }
        scheduled.clear()
        IamController.onSubscriptionResponse(response(true))
        assertTrue("retries are used up for the session", scheduled.isEmpty())

        IamController.onSessionStarted(now)
        IamController.onSubscriptionResponse(response(true))
        assertEquals(2, scheduled.size)
    }

    @Test
    fun turningOff_cancelsScheduledRetries() {
        start()
        IamController.onSubscriptionResponse(response(true))
        assertTrue(scheduled.isNotEmpty())
        IamController.onSubscriptionResponse(response(false))
        cdn.requests.clear()

        scheduled.forEach { it.second.run() }

        assertTrue(cdn.requests.isEmpty())
    }

    // MARK: - Foreground

    @Test
    fun foreground_skipsLaunch_respectsTheMinimumInterval() {
        serve(CDN1, "en")
        start()
        IamController.onSubscriptionResponse(response(true))
        cdn.requests.clear()

        IamController.onForeground() // launch: covered by registration
        now += IamController.FOREGROUND_MIN_INTERVAL_MS - 1
        IamController.onForeground() // too soon
        assertTrue(cdn.requests.isEmpty())

        now += 1
        IamController.onForeground()
        assertEquals(listOf("HEAD $CDN1/$APP/segment/segments.json", "HEAD $CDN1/$APP/inapp/en.json"), cdn.requests)
    }

    // MARK: - One fetch per file at a time

    @Test
    fun requestWhileRunning_runsOnceMoreAfterwards() {
        serve(CDN1, "en")
        start()
        pendingIo = mutableListOf()

        IamController.onSubscriptionResponse(response(true))
        IamController.onSubscriptionResponse(response(true))
        IamController.onSubscriptionResponse(response(true))
        assertEquals("one download per file in flight", 2, pendingIo!!.size)

        val first = pendingIo!!.toList()
        pendingIo!!.clear()
        first.forEach { it.run() }
        // Asked again while running: exactly one more round, not two.
        assertEquals(2, pendingIo!!.size)
    }

    // MARK: - Staleness

    @Test
    fun snapshot_isStaleAfter72hWithoutASuccessfulCheck() {
        serve(CDN1, "en")
        start()
        IamController.onSubscriptionResponse(response(true))

        assertTrue(snapshot.isFresh(now + IamSnapshot.STALE_LIMIT_MS))
        assertFalse(snapshot.isFresh(now + IamSnapshot.STALE_LIMIT_MS + 1))
        assertFalse(IamSnapshot().isFresh(now))
    }
}
