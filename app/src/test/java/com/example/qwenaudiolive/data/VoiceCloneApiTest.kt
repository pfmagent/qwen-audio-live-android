package com.example.qwenaudiolive.data

import com.example.qwenaudiolive.core.audio.WavWriter
import com.example.qwenaudiolive.core.protocol.Region
import com.example.qwenaudiolive.support.JsonValue
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class VoiceCloneApiTest {
    private lateinit var server: MockWebServer

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After fun tearDown() {
        server.shutdown()
    }

    private fun api() = VoiceCloneApi(endpoint = { server.url("/api/v1/services/audio/tts/customization").toString() })

    private fun ok(output: JsonValue, usage: Int = 1) = MockResponse().setResponseCode(200).setBody(
        JsonValue.of("output" to output, "usage" to JsonValue.of("count" to usage), "request_id" to "req_1").text
    )

    @Test fun createWithUrlSendsExpectedEnrollmentPayload() = runTest {
        server.enqueue(ok(JsonValue.of("voice_id" to "qwen-audio-4-live-mylive-abc123")))
        val res = api().create(Region.BEIJING, "key-123", "mylive", VoiceAudioSource.Url("https://example.com/sample.wav"), VoiceCreateOptions("zh", 12.0, true, true))
        assertTrue(res.isSuccess)
        assertEquals("qwen-audio-4-live-mylive-abc123", res.getOrThrow().voiceId)
        assertEquals(1, res.getOrThrow().usageCount)
        assertEquals("req_1", res.getOrThrow().requestId)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("Bearer key-123", req.getHeader("Authorization"))
        assertTrue(req.getHeader("Content-Type")!!.startsWith("application/json"))
        val body = JsonValue.parse(req.body.readUtf8())!!
        assertEquals("voice-enrollment", body["model"]?.string)
        assertEquals("create_voice", body["input"]?.get("action")?.string)
        assertEquals("qwen-audio-4-live", body["input"]?.get("target_model")?.string)
        assertEquals("mylive", body["input"]?.get("prefix")?.string)
        assertEquals("https://example.com/sample.wav", body["input"]?.get("audio")?.string)
        assertEquals("zh", body["input"]?.get("language_hints")?.array?.single()?.string)
        assertEquals(12.0, body["input"]?.get("max_prompt_audio_length")?.double!!, 0.0)
        assertEquals(true, body["input"]?.get("enable_preprocess")?.bool)
        assertEquals("true", body["input"]?.get("enable_volume_normalization")?.string)
        assertNull("api key must not be in body", body["api_key"])
    }

    @Test fun createWithBytesEncodesWavDataUri() = runTest {
        server.enqueue(ok(JsonValue.of("voice_id" to "id_1")))
        val wav = byteArrayOf(1, 2, 3, 4, 5, 6)
        val res = api().create(Region.SINGAPORE, "key", "abc", VoiceAudioSource.Bytes(wav, "audio/wav"))
        assertTrue(res.isSuccess)
        val body = JsonValue.parse(server.takeRequest().body.readUtf8())!!
        val audio = body["input"]?.get("audio")?.string!!
        assertTrue(audio.startsWith("data:audio/wav;base64,"))
        assertArrayEquals(wav, java.util.Base64.getDecoder().decode(audio.substringAfter(",")))
    }

    @Test fun createValidationRejectsBadPrefixUrlSizeAndTypeBeforeNetwork() = runTest {
        assertTrue(api().create(Region.BEIJING, "k", "bad prefix!", VoiceAudioSource.Url("https://example.com/a.wav")).isFailure)
        assertTrue(api().create(Region.BEIJING, "k", "ok", VoiceAudioSource.Url("http://insecure/a.wav")).isFailure)
        assertTrue(api().create(Region.BEIJING, "k", "ok", VoiceAudioSource.Bytes(ByteArray(10 * 1024 * 1024 + 1), "audio/wav")).isFailure)
        assertTrue(api().create(Region.BEIJING, "k", "ok", VoiceAudioSource.Bytes(byteArrayOf(1, 2), "application/pdf")).isFailure)
        assertTrue(api().create(Region.BEIJING, "", "ok", VoiceAudioSource.Url("https://example.com/a.wav")).isFailure)
        assertEquals(0, server.requestCount)
        assertNull(VoiceCloneApi.validatePrefix("mylive12"))
        assertNotNull(VoiceCloneApi.validatePrefix(""))
        assertNotNull(VoiceCloneApi.validatePrefix("abc_def"))
        assertNotNull(VoiceCloneApi.validatePrefix("abcdefghijk"))
    }

    @Test fun queryAndDeleteUseVoiceEnrollmentActions() = runTest {
        server.enqueue(ok(JsonValue.of("status" to "OK", "target_model" to "qwen-audio-4-live", "resource_link" to "link")))
        val q = api().query(Region.BEIJING, "k", "vid_1")
        assertTrue(q.isSuccess)
        assertEquals(VoiceStatus.OK, q.getOrThrow().status)
        assertEquals("qwen-audio-4-live", q.getOrThrow().targetModel)
        val qb = JsonValue.parse(server.takeRequest().body.readUtf8())!!
        assertEquals("query_voice", qb["input"]?.get("action")?.string)
        assertEquals("vid_1", qb["input"]?.get("voice_id")?.string)

        server.enqueue(ok(JsonValue.Obj(emptyMap())))
        val d = api().delete(Region.BEIJING, "k", "vid_1")
        assertTrue(d.isSuccess)
        val db = JsonValue.parse(server.takeRequest().body.readUtf8())!!
        assertEquals("delete_voice", db["input"]?.get("action")?.string)
        assertEquals("vid_1", db["input"]?.get("voice_id")?.string)
    }

    @Test fun pollKeepsQueryingWhileDeployingAndStopsOnOkOrUndeployed() = runTest {
        server.enqueue(ok(JsonValue.of("status" to "DEPLOYING")))
        server.enqueue(ok(JsonValue.of("status" to "DEPLOYING")))
        server.enqueue(ok(JsonValue.of("status" to "OK")))
        val attempts = ArrayList<String?>()
        val res = api().poll(Region.BEIJING, "k", "vid", attempts = 5, intervalMs = 0) { n, q -> attempts.add("$n:${q.rawStatus}") }
        assertTrue(res.isSuccess)
        assertEquals(VoiceStatus.OK, res.getOrThrow().status)
        assertEquals(listOf("1:DEPLOYING", "2:DEPLOYING", "3:OK"), attempts)
        assertEquals(3, server.requestCount)

        server.enqueue(ok(JsonValue.of("status" to "UNDEPLOYED")))
        val bad = api().poll(Region.BEIJING, "k", "vid2", attempts = 3, intervalMs = 0)
        assertEquals(VoiceStatus.UNDEPLOYED, bad.getOrThrow().status)
    }

    @Test fun pollAfterCapReturnsDeployingForLaterResume() = runTest {
        repeat(2) { server.enqueue(ok(JsonValue.of("status" to "DEPLOYING"))) }
        val res = api().poll(Region.BEIJING, "k", "vid", attempts = 2, intervalMs = 0)
        assertEquals(VoiceStatus.DEPLOYING, res.getOrThrow().status)
    }

    @Test fun httpErrorsMapToChineseMessagesWithoutKey() = runTest {
        server.enqueue(MockResponse().setResponseCode(401).setBody("{\"code\":\"InvalidApiKey\",\"message\":\"bad key\"}"))
        val r = api().create(Region.BEIJING, "secret-key-value", "ok", VoiceAudioSource.Url("https://example.com/a.wav"))
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("API Key"))
        assertFalse(r.exceptionOrNull()!!.message!!.contains("secret-key-value"))
        server.enqueue(MockResponse().setResponseCode(400).setBody("{\"code\":\"InvalidParameter\",\"message\":\"bad prefix\"}"))
        val r2 = api().query(Region.BEIJING, "secret-key-value", "vid")
        assertTrue(r2.isFailure)
        assertTrue(r2.exceptionOrNull()!!.message!!.contains("请求参数被拒绝"))
    }

    @Test fun wavWriterRoundTripsPcmAndInspectsDuration() {
        val pcm = ByteArray(16000 * 2 * 2) // 2 seconds
        val wav = WavWriter.pcm16ToWav(pcm)
        val info = WavWriter.inspect(wav)
        assertNotNull(info)
        assertEquals(16000, info!!.sampleRate)
        assertEquals(1, info.channels)
        assertEquals(16, info.bits)
        assertEquals(2000L, info.durationMs)
        assertEquals(pcm.size + 44, wav.size)
        assertArrayEquals(pcm, wav.copyOfRange(44, wav.size))
        assertNull(WavWriter.inspect("not a wav".toByteArray()))
    }

    @Test fun voiceRepositoryPersistsAndRemovesRecords() {
        val dir = File(System.getProperty("java.io.tmpdir"), "qwen-voices-${System.nanoTime()}").apply { mkdirs() }
        val repo = VoiceRepository(dir)
        val rec = VoiceRecord("qwen-audio-4-live-mylive-1", "mylive", Region.BEIJING, VoiceStatus.DEPLOYING, 100, 100, note = "n")
        repo.upsert(rec)
        assertEquals(1, repo.records.value.size)
        repo.upsert(rec.copy(status = VoiceStatus.OK, updatedAt = 200))
        assertEquals(VoiceStatus.OK, repo.records.value.single().status)
        val again = VoiceRepository(dir)
        assertEquals(1, again.records.value.size)
        assertEquals(VoiceStatus.OK, again.records.value.single().status)
        again.remove(rec.id)
        assertTrue(again.records.value.isEmpty())
        assertTrue(VoiceRepository(dir).records.value.isEmpty())
        dir.deleteRecursively()
    }
}
