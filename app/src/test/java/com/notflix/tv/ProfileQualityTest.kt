package com.notflix.tv

import com.notflix.tv.data.CreateProfileResult
import com.notflix.tv.data.DevicePoll
import com.notflix.tv.data.NotflixApi
import com.notflix.tv.data.PersistentCookieJar
import com.notflix.tv.data.SavedServer
import com.notflix.tv.data.ServerConfig
import com.notflix.tv.data.ServerOrigin
import com.notflix.tv.data.SourceChoices
import com.notflix.tv.data.SourcesResponse
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Playback-quality presets, the Source list and device sign-in against recorded server answers. */
class ProfileQualityTest {
    private val server = MockWebServer()
    private lateinit var api: NotflixApi
    private lateinit var jar: PersistentCookieJar
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; coerceInputValues = true; isLenient = true }

    @Before fun setUp() {
        server.start()
        val prefs = FakePrefs()
        val url = server.url("/").toString().trimEnd('/')
        val config = ServerConfig(prefs).apply { save(SavedServer(url)) }
        jar = PersistentCookieJar(prefs).apply { bindTo(ServerOrigin.of(url)!!) }
        api = NotflixApi(OkHttpClient.Builder().cookieJar(jar).build(), config, jar)
    }

    @After fun tearDown() = server.close()

    private fun respond(body: String, code: Int = 200, vararg headers: Pair<String, String>) =
        server.enqueue(MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").apply { headers.forEach { (k, v) -> addHeader(k, v) } }.build())

    // A current server's answer (shape of src/app/api/playback/sources with scope=all).
    private val newServer = """
      {"provider":"real-debrid","scope":"all",
       "sourceQuality":{"preset":"720p","label":"720p","summary":"Auto picks up to 720p.","maxResolution":720,"active":true},
       "candidates":[
        {"index":0,"label":"Movie.2160p.WEB-DL.HDR","quality":"4K","facts":{"resolution":2160,"fileBytes":12357000000,"pack":false},
         "limit":{"status":"outside","reasons":["4K is above 720p","12.35 GB is not under 1.9 GB"]},"traits":{"resolution":2160,"videoCodec":"hevc","hdr":true,"sourceType":"web-dl"}},
        {"index":1,"label":"Movie.720p.BluRay\nMovie.720p.mkv","quality":"720p","facts":{"resolution":720,"fileBytes":1899999999,"pack":false},
         "limit":{"status":"within","reasons":[]},"traits":{"resolution":720,"videoCodec":"h264","sourceType":"bdrip"},"prediction":{"mode":"DirectPlay","modeLabel":"Direct play"}},
        {"index":2,"label":"Movie.720p.WEBRip","facts":{"resolution":720,"fileBytes":null,"pack":false},
         "limit":{"status":"unknown","reasons":["File size unknown"]},"traits":{"resolution":720,"sourceType":"webrip"}}
       ]}
    """.trimIndent()

    @Test fun sourceListShowsOnlyVideosWithinTheLimitUntilShowAll() {
        val res = json.decodeFromString(SourcesResponse.serializer(), newServer)
        assertEquals("Auto picks up to 720p.", res.sourceQuality?.summary)
        assertEquals(listOf(1), SourceChoices.visible(res.candidates, showAll = false, currentIndex = null).map { it.index })
        assertEquals(2, SourceChoices.hiddenCount(res.candidates, currentIndex = null))
        // The video that is playing stays visible even when it is outside the limit (Play anyway).
        assertEquals(listOf(0, 1), SourceChoices.visible(res.candidates, showAll = false, currentIndex = 0).map { it.index })
        assertEquals(listOf(0, 1, 2), SourceChoices.visible(res.candidates, showAll = true, currentIndex = null).map { it.index })
        assertFalse(SourceChoices.noneWithin(res.candidates))
        assertEquals("4K is above 720p · 12.35 GB is not under 1.9 GB", SourceChoices.reason(res.candidates[0]))
        assertNull(SourceChoices.reason(res.candidates[1]))
    }

    @Test fun factsUseViewerLabelsAndNeverRoundIntoALimit() {
        val res = json.decodeFromString(SourcesResponse.serializer(), newServer)
        assertEquals("4K · 12.35 GB · WEB-DL · HEVC · HDR", SourceChoices.facts(res.candidates[0]))
        assertEquals("720p · 1.89 GB · BDRip · H.264 · Direct Play", SourceChoices.facts(res.candidates[1]))
        assertEquals("720p · Repackage", SourceChoices.facts(res.candidates[2], playingMode = "Remux").replace(" · WEBRip", ""))
        assertEquals("1.9 GB", SourceChoices.sizeLabel(1_900_000_000))
        assertEquals("98 GB", SourceChoices.sizeLabel(98_000_000_000))
        assertEquals("950 MB", SourceChoices.sizeLabel(950_400_000))
    }

    @Test fun olderServersWithoutLimitsListEverything() {
        val old = """{"provider":"real-debrid","candidates":[{"index":0,"label":"A","quality":"4K"},{"index":1,"label":"B","quality":"720p"}]}"""
        val res = json.decodeFromString(SourcesResponse.serializer(), old)
        assertNull(res.sourceQuality)
        assertEquals(listOf(0, 1), SourceChoices.visible(res.candidates, showAll = false, currentIndex = null).map { it.index })
        assertEquals(0, SourceChoices.hiddenCount(res.candidates, currentIndex = null))
        assertFalse(SourceChoices.noneWithin(res.candidates))
    }

    @Test fun nothingWithinTheLimitIsDetected() {
        val res = json.decodeFromString(SourcesResponse.serializer(), newServer.replace("\"status\":\"within\"", "\"status\":\"outside\""))
        assertTrue(SourceChoices.noneWithin(res.candidates))
        assertTrue(SourceChoices.visible(res.candidates, showAll = false, currentIndex = null).isEmpty())
    }

    @Test fun healthTellsWhetherDeviceSignInExists() = runTest {
        respond("""{"ok":true,"service":"notflix","apiVersion":1,"auth":["password","device"],"features":["profile-quality"]}""")
        assertTrue(api.healthInfo().deviceSignIn)
        respond("""{"ok":true,"service":"notflix","apiVersion":1,"auth":["password"]}""")
        val old = api.healthInfo()
        assertFalse(old.deviceSignIn)
        assertFalse("profile-quality" in old.features)
    }

    @Test fun deviceSignInPollsUntilApprovedAndKeepsTheSessionCookie() = runTest {
        respond("""{"deviceCode":"secret-device-code-0123456789","userCode":"BCDF-GHJK","verificationUri":"https://notflix.example.test/link","verificationUriComplete":"https://notflix.example.test/link?code=BCDF-GHJK","expiresIn":600,"interval":5}""")
        val code = api.startDeviceSignIn("TV · Test", "android-tv")
        assertEquals("BCDF-GHJK", code.userCode)
        val start = server.takeRequest()
        assertEquals("/api/auth/device/start", start.url.encodedPath)
        assertEquals("TV · Test", json.parseToJsonElement(start.body!!.utf8()).jsonObject["deviceName"]!!.jsonPrimitive.content)

        respond("""{"error":"Waiting for approval.","code":"authorization_pending"}""", 428)
        assertEquals(DevicePoll.Pending, api.pollDeviceSignIn(code.deviceCode))
        respond("""{"error":"Polling too fast.","code":"slow_down"}""", 429)
        assertEquals(DevicePoll.SlowDown, api.pollDeviceSignIn(code.deviceCode))
        respond("""{"user":{"id":"u1","name":"household","role":"user","auth":"device"}}""", 200, "Set-Cookie" to "notflix_session=u1.9.0.gabc.sig; Path=/; HttpOnly; Max-Age=2592000")
        assertEquals(DevicePoll.Approved, api.pollDeviceSignIn(code.deviceCode))
        assertTrue(api.hasSession())
        respond("""{"error":"Sign-in was declined.","code":"access_denied"}""", 403)
        assertEquals(DevicePoll.Denied, api.pollDeviceSignIn(code.deviceCode))
        respond("""{"error":"This code has expired.","code":"expired_token"}""", 410)
        assertEquals(DevicePoll.Expired, api.pollDeviceSignIn(code.deviceCode))
    }

    @Test fun createProfileSendsTheChosenPresetAndHandlesThePasswordRule() = runTest {
        respond("""{"profile":{"id":"p9","name":"Den","sourceQuality":"4k-unlimited","sourceQualityLabel":"4K · No size limit"},"state":{"profiles":[{"id":"p9","name":"Den"}],"activeProfileId":null}}""")
        val created = api.createProfile("Den", isKids = false, sourceQuality = "4k-unlimited") as CreateProfileResult.Created
        assertEquals("4K · No size limit", created.profile?.sourceQualityLabel)
        val body = json.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject
        assertEquals("create", body["action"]!!.jsonPrimitive.content)
        assertEquals("4k-unlimited", body["sourceQuality"]!!.jsonPrimitive.content)

        respond("""{"error":"Enter the account password to add a profile without maturity restrictions.","code":"password_required"}""", 403)
        assertTrue(api.createProfile("Den 2", isKids = false, sourceQuality = "720p") is CreateProfileResult.PasswordRequired)
        respond("""{"error":"Kids profiles cannot add profiles.","code":"restricted_profile"}""", 403)
        val refused = api.createProfile("Den 3", isKids = false, sourceQuality = null) as CreateProfileResult.Refused
        assertEquals("Kids profiles cannot add profiles.", refused.message)
    }
}
