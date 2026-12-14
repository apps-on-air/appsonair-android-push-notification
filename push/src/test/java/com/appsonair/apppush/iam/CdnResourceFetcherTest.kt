package com.appsonair.apppush.iam

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** A3: one file refresh, HEAD then GET, ordered CDN fallback, never a bad copy saved (§8.4). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CdnResourceFetcherTest {

    @Test
    fun savedFiles_areTiedToTheAppId() {
        val body = """{"v":1,"segments":[]}""".toByteArray()
        val meta = CdnFileMeta("cdn.example", "e1", null, IamFileStore.sha256Hex(body), now)
        assertTrue(IamFileStore(dir, "app-a").save(CdnResource.Segments, body, meta))
        assertEquals("app-a", IamFileStore(dir, "app-a").readMeta(CdnResource.Segments)!!.appId)
        assertTrue(IamFileStore(dir, "app-a").load(CdnResource.Segments) != null)
        assertNull(IamFileStore(dir, "app-b").load(CdnResource.Segments))
        // Saved before the app id was recorded: kept.
        assertTrue(IamFileStore(dir).save(CdnResource.Segments, body, meta))
        assertTrue(IamFileStore(dir, "app-b").load(CdnResource.Segments) != null)
    }

    private companion object {
        const val APP = "app-1"
        const val SEG = "$APP/segment/segments.json"
        const val CDN1 = "cdn1.appsonair.com"
        const val CDN2 = "cdn2.appsonair.com"
        const val CDN3 = "cdn3.appsonair.com"
        val DOMAINS = listOf(CDN1, CDN2, CDN3)
        const val V1 = """{"v":1,"segments":[]}"""
        const val V2 = """{"v":1,"segments":[{"id":"s-vip"}]}"""
    }

    private lateinit var dir: File
    private lateinit var store: IamFileStore
    private val cdn = FakeCdn()
    private var now = 1_000_000L
    private lateinit var fetcher: CdnResourceFetcher

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        dir = File(context.cacheDir, "iam-test").apply { deleteRecursively(); mkdirs() }
        store = IamFileStore(dir)
        fetcher = CdnResourceFetcher(cdn, store, APP) { now }
    }

    private fun fetch() = fetcher.fetch(CdnResource.Segments, DOMAINS)

    private fun saved() = store.load(CdnResource.Segments)

    // MARK: - HEAD then GET

    @Test
    fun noSavedCopy_headThenGet_savesTheGetsVersion() {
        cdn.put(CDN1, SEG, FakeCdn.File(V1, etag = "\"get-1\"", headEtag = "\"head-1\""))

        val outcome = fetch()

        assertTrue(outcome is FetchOutcome.Updated)
        assertEquals(listOf("HEAD $CDN1/$SEG", "GET $CDN1/$SEG"), cdn.requests)
        val meta = saved()!!.meta
        assertEquals("\"get-1\"", meta.etag)
        assertEquals(CDN1, meta.domain)
        assertEquals(now, meta.fetchedAtMs)
        assertEquals(V1, String(saved()!!.body))
    }

    @Test
    fun sameVersionOnSameDomain_isUnchangedWithoutGet_andRefreshesTheCheckTime() {
        cdn.put(CDN1, SEG, FakeCdn.File(V1, etag = "\"e1\""))
        fetch()
        cdn.requests.clear()
        now += 60_000

        val outcome = fetch()

        assertTrue(outcome is FetchOutcome.Unchanged)
        assertEquals(listOf("HEAD $CDN1/$SEG"), cdn.requests)
        assertEquals(now, saved()!!.meta.fetchedAtMs)
    }

    @Test
    fun newVersion_isDownloadedAndReplacesTheCopy() {
        val file = FakeCdn.File(V1, etag = "\"e1\"")
        cdn.put(CDN1, SEG, file)
        fetch()
        file.body = V2; file.etag = "\"e2\""

        val outcome = fetch()

        assertTrue(outcome is FetchOutcome.Updated)
        assertEquals(V2, String(saved()!!.body))
        assertEquals("\"e2\"", saved()!!.meta.etag)
    }

    @Test
    fun differentEtagSameContent_isUnchanged_withTheNewValidatorsSaved() {
        val file = FakeCdn.File(V1, etag = "\"e1\"")
        cdn.put(CDN1, SEG, file)
        fetch()
        file.etag = "\"e1-recompressed\""

        val outcome = fetch()

        assertTrue(outcome is FetchOutcome.Unchanged)
        assertEquals("\"e1-recompressed\"", saved()!!.meta.etag)
    }

    @Test
    fun noValidators_getsAndComparesContent() {
        cdn.put(CDN1, SEG, FakeCdn.File(V1))
        fetch()
        cdn.requests.clear()

        val outcome = fetch()

        assertTrue(outcome is FetchOutcome.Unchanged)
        assertEquals(listOf("HEAD $CDN1/$SEG", "GET $CDN1/$SEG"), cdn.requests)
    }

    @Test
    fun lastModified_isUsedWhenThereIsNoEtag() {
        cdn.put(CDN1, SEG, FakeCdn.File(V1, lastModified = "Wed, 21 Oct 2026 07:28:00 GMT"))
        fetch()
        cdn.requests.clear()

        assertTrue(fetch() is FetchOutcome.Unchanged)
        assertEquals(listOf("HEAD $CDN1/$SEG"), cdn.requests)
    }

    @Test
    fun validatorsFromAnotherDomain_doNotCount() {
        cdn.put(CDN1, SEG, FakeCdn.File(V1, etag = "\"e1\""))
        cdn.put(CDN2, SEG, FakeCdn.File(V1, etag = "\"e1\""))
        fetch()
        cdn.unreachable += CDN1
        cdn.requests.clear()

        val outcome = fetch()

        // Same ETag string on CDN 2, but ETags are not portable: GET, then the content matches.
        assertTrue(outcome is FetchOutcome.Unchanged)
        assertEquals(listOf("HEAD $CDN1/$SEG", "HEAD $CDN2/$SEG", "GET $CDN2/$SEG"), cdn.requests)
        assertEquals(CDN2, saved()!!.meta.domain)
    }

    @Test
    fun head405_usesGet_andSkipsHeadThereFromThenOn() {
        cdn.put(CDN1, SEG, FakeCdn.File(V1, etag = "\"e1\""))
        cdn.override(CDN1, "HEAD", 405)

        assertTrue(fetch() is FetchOutcome.Updated)
        cdn.requests.clear()
        assertTrue(fetch() is FetchOutcome.Unchanged)

        assertEquals(listOf("GET $CDN1/$SEG"), cdn.requests)
    }

    // MARK: - Fallback

    @Test
    fun missingOnFirstCdn_usesTheNext_andNeverContactsTheRest() {
        cdn.put(CDN2, SEG, FakeCdn.File(V1, etag = "\"e1\""))
        cdn.put(CDN3, SEG, FakeCdn.File(V2, etag = "\"e3\""))

        assertTrue(fetch() is FetchOutcome.Updated)

        assertEquals(listOf("HEAD $CDN1/$SEG", "HEAD $CDN2/$SEG", "GET $CDN2/$SEG"), cdn.requests)
        assertEquals(V1, String(saved()!!.body))
    }

    @Test
    fun headOkButGetFails_nextCdnStartsAgainAtHead() {
        cdn.put(CDN1, SEG, FakeCdn.File(V1, etag = "\"e1\""))
        cdn.override(CDN1, "GET", 503)
        cdn.put(CDN2, SEG, FakeCdn.File(V1, etag = "\"e2\""))

        assertTrue(fetch() is FetchOutcome.Updated)

        assertEquals(
            listOf("HEAD $CDN1/$SEG", "GET $CDN1/$SEG", "HEAD $CDN2/$SEG", "GET $CDN2/$SEG"),
            cdn.requests
        )
    }

    @Test
    fun throttledOrBrokenCdn_isSkipped() {
        cdn.override(CDN1, "HEAD", 429)
        cdn.unreachable += CDN2
        cdn.put(CDN3, SEG, FakeCdn.File(V1))

        assertTrue(fetch() is FetchOutcome.Updated)
        assertEquals(CDN3, saved()!!.meta.domain)
    }

    @Test
    fun invalidBodies_neverReplaceTheSavedCopy() {
        cdn.put(CDN1, SEG, FakeCdn.File(V1, etag = "\"e1\""))
        fetch()
        val good = saved()!!

        cdn.put(CDN1, SEG, FakeCdn.File("not json", etag = "\"x1\""))
        cdn.put(CDN2, SEG, FakeCdn.File("""{"v":2,"segments":[]}""", etag = "\"x2\""))
        cdn.put(CDN3, SEG, FakeCdn.File("""{"v":1}""", etag = "\"x3\""))

        val outcome = fetch()

        assertTrue(outcome is FetchOutcome.Failed)
        assertFalse((outcome as FetchOutcome.Failed).allNotFound)
        assertEquals(good.meta, saved()!!.meta)
        assertEquals(V1, String(saved()!!.body))
    }

    @Test
    fun tooLargeBody_isRejected() {
        cdn.put(CDN1, SEG, FakeCdn.File("""{"v":1,"segments":[],"pad":"${"x".repeat(600 * 1024)}"}"""))
        cdn.put(CDN2, SEG, FakeCdn.File(V1))

        assertTrue(fetch() is FetchOutcome.Updated)
        assertEquals(CDN2, saved()!!.meta.domain)
    }

    @Test
    fun missingEverywhere_reportsAllNotFound() {
        val outcome = fetch() as FetchOutcome.Failed
        assertTrue(outcome.allNotFound)
        assertNull(saved())
    }

    @Test
    fun timeBudget_stopsTryingFurtherCdns() {
        cdn.unreachable += CDN1
        cdn.put(CDN2, SEG, FakeCdn.File(V1))
        val slow = object : CdnTransport {
            override fun execute(method: String, url: String, maxBodyBytes: Long): CdnResponse {
                now += CdnResourceFetcher.BUDGET_MS
                return cdn.execute(method, url, maxBodyBytes)
            }
        }
        val outcome = CdnResourceFetcher(slow, store, APP) { now }.fetch(CdnResource.Segments, DOMAINS)

        assertTrue(outcome is FetchOutcome.Failed)
        assertEquals(listOf("HEAD $CDN1/$SEG"), cdn.requests)
    }

    @Test
    fun domains_areSanitised() {
        assertEquals(
            listOf("cdn1.appsonair.com", "cdn2.appsonair.com"),
            CdnResourceFetcher.sanitize(listOf(" CDN1.appsonair.com", "cdn1.appsonair.com", "https://x.com", "cdn2.appsonair.com"))
        )
    }

    @Test
    fun dateHeader_givesTheClockOffset() {
        // Device clock 30 s behind the server.
        cdn.dateHeader = "Wed, 21 Oct 2015 07:28:00 GMT"
        now = 1445412480000L - 30_000
        cdn.put(CDN1, SEG, FakeCdn.File(V1))

        fetch()

        assertEquals(30_000L, fetcher.clockOffsetMs)
    }

    // MARK: - File store and resources

    @Test
    fun store_ignoresABodyThatDoesNotMatchItsChecksum() {
        cdn.put(CDN1, SEG, FakeCdn.File(V1))
        fetch()
        File(dir, "segments.json").writeText(V2)

        assertNull(saved())
    }

    @Test
    fun store_ignoresABodyWithoutMetadata() {
        cdn.put(CDN1, SEG, FakeCdn.File(V1))
        fetch()
        File(dir, "segments.meta.json").delete()

        assertNull(saved())
    }

    @Test
    fun messagesFile_pathAndValidation() {
        val resource = CdnResource.Messages("es")
        assertEquals("inapp/es.json", resource.path)
        assertEquals("inapp_es", resource.fileName)
        assertNull(resource.validate(JSONObject("""{"v":1,"messages":[]}""")))
        assertEquals("messages is not an array", resource.validate(JSONObject("""{"v":1,"segments":[]}""")))
    }

    @Test
    fun languageChain() {
        assertEquals(listOf("pt-br", "pt", "en"), CdnResource.languageCandidates("pt_BR"))
        assertEquals(listOf("es", "en"), CdnResource.languageCandidates("es"))
        assertEquals(listOf("en"), CdnResource.languageCandidates("en"))
        assertEquals(listOf("en"), CdnResource.languageCandidates("../etc"))
        assertEquals(listOf("en"), CdnResource.languageCandidates(null))
    }
}
