package dev.omalauncher.voice

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.Locale

class CloudVoiceAdaptersTest {
    private val samplePcm = byteArrayOf(0, 0, 1, 0, -1, -1, 2, 0)

    @Test
    fun openAiSttAndTtsMatchSpec() {
        val cfg =
            CloudProvider.OpenAi.defaultConfig().copy(
                apiKey = "sk-test",
                sttModel = "whisper-1",
                ttsModel = "gpt-4o-mini-tts",
                ttsVoice = "alloy",
            )
        val stt = CloudVoiceAdapters.buildSttRequest(CloudProvider.OpenAi, cfg, samplePcm, Locale.US, boundary = "BOUND")
        assertEquals("https://api.openai.com/v1/audio/transcriptions", stt.url)
        assertEquals("Bearer sk-test", stt.headers["Authorization"])
        assertEquals("multipart/form-data; boundary=BOUND", stt.headers["Content-Type"])
        val sttBody = String(stt.body!!, Charsets.UTF_8)
        assertTrue(sttBody.contains("name=\"model\"\r\n\r\nwhisper-1"))
        assertTrue(sttBody.contains("name=\"language\"\r\n\r\nen"))
        assertTrue(sttBody.contains("name=\"file\"; filename=\"audio.wav\""))
        assertEquals("hello world", CloudVoiceAdapters.parseSttResponse(CloudProvider.OpenAi, """{"text":" hello world "}"""))

        val tts = CloudVoiceAdapters.buildTtsRequest(CloudProvider.OpenAi, cfg, "Hi", 1.25f, Locale.US)
        assertEquals("https://api.openai.com/v1/audio/speech", tts.http.url)
        assertEquals("mp3", tts.fileExtension)
        assertNull(tts.jsonAudioField)
        assertEquals("Bearer sk-test", tts.http.headers["Authorization"])
        val ttsJson = JSONObject(String(tts.http.body!!, Charsets.UTF_8))
        assertEquals("gpt-4o-mini-tts", ttsJson.getString("model"))
        assertEquals("alloy", ttsJson.getString("voice"))
        assertEquals("Hi", ttsJson.getString("input"))
        assertEquals(1.25, ttsJson.getDouble("speed"), 0.001)
    }

    @Test
    fun deepgramSttAndTtsMatchSpec() {
        val cfg =
            CloudProvider.Deepgram.defaultConfig().copy(
                apiKey = "dg-key",
                sttModel = "nova-3",
                ttsModel = "aura-2-thalia-en",
            )
        val stt = CloudVoiceAdapters.buildSttRequest(CloudProvider.Deepgram, cfg, samplePcm, Locale("in", "ID"))
        assertEquals("https://api.deepgram.com/v1/listen?model=nova-3&language=id&smart_format=true", stt.url)
        assertEquals("Token dg-key", stt.headers["Authorization"])
        assertEquals("audio/wav", stt.headers["Content-Type"])
        assertArrayEquals(wrapWav(samplePcm, 16_000, 1, 16), stt.body)
        val dgJson = """{"results":{"channels":[{"alternatives":[{"transcript":" halo dunia "}]}]}}"""
        assertEquals("halo dunia", CloudVoiceAdapters.parseSttResponse(CloudProvider.Deepgram, dgJson))

        val tts = CloudVoiceAdapters.buildTtsRequest(CloudProvider.Deepgram, cfg, "Test", 1.0f, Locale.US)
        assertEquals("https://api.deepgram.com/v1/speak?model=aura-2-thalia-en&encoding=mp3", tts.http.url)
        assertEquals("Token dg-key", tts.http.headers["Authorization"])
        assertEquals("mp3", tts.fileExtension)
        assertEquals("Test", JSONObject(String(tts.http.body!!, Charsets.UTF_8)).getString("text"))

        val fluxFromV1 =
            CloudVoiceAdapters.buildTtsRequest(
                CloudProvider.Deepgram,
                cfg.copy(ttsBaseUrl = "https://api.deepgram.com/v1", ttsModel = "flux-dewi-id"),
                "Halo",
                1.0f,
                Locale("in", "ID"),
            )
        assertEquals("https://api.deepgram.com/v2/speak?model=flux-dewi-id&encoding=mp3", fluxFromV1.http.url)

        val fluxFromV2 =
            CloudVoiceAdapters.buildTtsRequest(
                CloudProvider.Deepgram,
                cfg.copy(ttsBaseUrl = "https://api.deepgram.com/v2", ttsModel = "flux-fajar-id"),
                "Halo",
                1.0f,
                Locale("in", "ID"),
            )
        assertEquals("https://api.deepgram.com/v2/speak?model=flux-fajar-id&encoding=mp3", fluxFromV2.http.url)

        val auraFromV2 =
            CloudVoiceAdapters.buildTtsRequest(
                CloudProvider.Deepgram,
                cfg.copy(ttsBaseUrl = "https://api.deepgram.com/v2", ttsModel = "aura-2-thalia-en"),
                "Hello",
                1.0f,
                Locale.US,
            )
        assertEquals("https://api.deepgram.com/v1/speak?model=aura-2-thalia-en&encoding=mp3", auraFromV2.http.url)
    }

    @Test
    fun elevenLabsSttAndTtsMatchSpec() {
        val cfg =
            CloudProvider.ElevenLabs.defaultConfig().copy(
                apiKey = "xi-secret",
                sttModel = "scribe_v2",
                ttsModel = "eleven_multilingual_v2",
                ttsVoice = "voice 123",
            )
        val stt = CloudVoiceAdapters.buildSttRequest(CloudProvider.ElevenLabs, cfg, samplePcm, Locale.FRENCH, boundary = "EL")
        assertEquals("https://api.elevenlabs.io/v1/speech-to-text", stt.url)
        assertEquals("xi-secret", stt.headers["xi-api-key"])
        val sttBody = String(stt.body!!, Charsets.UTF_8)
        assertTrue(sttBody.contains("name=\"model_id\"\r\n\r\nscribe_v2"))
        assertTrue(sttBody.contains("name=\"language_code\"\r\n\r\nfr"))
        assertEquals("bonjour", CloudVoiceAdapters.parseSttResponse(CloudProvider.ElevenLabs, """{"text":"bonjour"}"""))

        val normalTts = CloudVoiceAdapters.buildTtsRequest(CloudProvider.ElevenLabs, cfg, "Bonjour", 1.0f, Locale.FRENCH)
        assertEquals("https://api.elevenlabs.io/v1/text-to-speech/voice%20123?output_format=mp3_44100_128", normalTts.http.url)
        assertEquals("xi-secret", normalTts.http.headers["xi-api-key"])
        val normalJson = JSONObject(String(normalTts.http.body!!, Charsets.UTF_8))
        assertEquals("eleven_multilingual_v2", normalJson.getString("model_id"))
        assertEquals("Bonjour", normalJson.getString("text"))
        assertFalse(normalJson.has("voice_settings"))

        val fastTts = CloudVoiceAdapters.buildTtsRequest(CloudProvider.ElevenLabs, cfg, "Bonjour", 2.0f, Locale.FRENCH)
        val fastJson = JSONObject(String(fastTts.http.body!!, Charsets.UTF_8))
        assertEquals(1.2, fastJson.getJSONObject("voice_settings").getDouble("speed"), 0.001)
    }

    @Test
    fun googleCloudSttAndTtsMatchSpec() {
        val cfg =
            CloudProvider.Google.defaultConfig().copy(
                apiKey = "goog-key",
                sttModel = "latest_short",
                ttsVoice = "id-ID-Wavenet-A",
            )
        val stt = CloudVoiceAdapters.buildSttRequest(CloudProvider.Google, cfg, samplePcm, Locale("in", "ID"))
        assertEquals("https://speech.googleapis.com/v1/speech:recognize", stt.url)
        assertEquals("goog-key", stt.headers["X-Goog-Api-Key"])
        val sttJson = JSONObject(String(stt.body!!, Charsets.UTF_8))
        assertEquals("LINEAR16", sttJson.getJSONObject("config").getString("encoding"))
        assertEquals(16_000, sttJson.getJSONObject("config").getInt("sampleRateHertz"))
        assertEquals("id-ID", sttJson.getJSONObject("config").getString("languageCode"))
        assertEquals("latest_short", sttJson.getJSONObject("config").getString("model"))
        assertEquals(Base64.getEncoder().encodeToString(samplePcm), sttJson.getJSONObject("audio").getString("content"))

        val response = """{"results":[{"alternatives":[{"transcript":"selamat"}]},{"alternatives":[{"transcript":"pagi"}]}]}"""
        assertEquals("selamat pagi", CloudVoiceAdapters.parseSttResponse(CloudProvider.Google, response))

        val tts = CloudVoiceAdapters.buildTtsRequest(CloudProvider.Google, cfg, "Halo", 1.5f, Locale.US)
        assertEquals("https://texttospeech.googleapis.com/v1/text:synthesize", tts.http.url)
        assertEquals("goog-key", tts.http.headers["X-Goog-Api-Key"])
        assertEquals("audioContent", tts.jsonAudioField)
        val ttsJson = JSONObject(String(tts.http.body!!, Charsets.UTF_8))
        assertEquals("id-ID", ttsJson.getJSONObject("voice").getString("languageCode"))
        assertEquals("id-ID-Wavenet-A", ttsJson.getJSONObject("voice").getString("name"))
        assertEquals("MP3", ttsJson.getJSONObject("audioConfig").getString("audioEncoding"))
        assertEquals(1.5, ttsJson.getJSONObject("audioConfig").getDouble("speakingRate"), 0.001)

        val audioBytes = byteArrayOf(1, 2, 3, 4)
        val encoded = Base64.getEncoder().encodeToString(audioBytes)
        val decoded = CloudVoiceAdapters.decodeTtsAudio(tts, """{"audioContent":"$encoded"}""".toByteArray(Charsets.UTF_8))
        assertArrayEquals(audioBytes, decoded)
    }

    @Test
    fun speechmaticsBatchAndTtsMatchSpec() {
        val cfg =
            CloudProvider.Speechmatics.defaultConfig().copy(
                apiKey = "sm-key",
                sttBaseUrl = "https://us1.asr.api.speechmatics.com/v2",
                sttModel = "enhanced",
                ttsVoice = "theo",
            )
        val submit = CloudVoiceAdapters.buildSpeechmaticsSubmitRequest(cfg, samplePcm, Locale.US, boundary = "SM")
        assertEquals("https://us1.asr.api.speechmatics.com/v2/jobs", submit.url)
        assertEquals("Bearer sm-key", submit.headers["Authorization"])
        val submitBody = String(submit.body!!, Charsets.UTF_8)
        assertTrue(submitBody.contains("name=\"config\""))
        assertTrue(submitBody.contains("Content-Type: application/json"))
        assertTrue(submitBody.contains("\"model\":\"enhanced\""))
        assertFalse(submitBody.contains("operating_point"))
        assertTrue(submitBody.contains("name=\"data_file\"; filename=\"audio.wav\""))

        assertEquals("abc-123", CloudVoiceAdapters.parseSpeechmaticsJobId("""{"id":"abc-123"}"""))
        assertEquals("done", CloudVoiceAdapters.parseSpeechmaticsJobStatus("""{"job":{"status":"DONE"}}"""))
        assertEquals(
            "https://us1.asr.api.speechmatics.com/v2/jobs/abc-123",
            CloudVoiceAdapters.buildSpeechmaticsPollRequest(cfg, "abc-123").url,
        )
        assertEquals(
            "https://us1.asr.api.speechmatics.com/v2/jobs/abc-123/transcript?format=json-v2",
            CloudVoiceAdapters.buildSpeechmaticsTranscriptRequest(cfg, "abc-123").url,
        )

        val transcriptJson =
            """
            {
              "results": [
                {"type": "word", "alternatives": [{"content": "Hello"}]},
                {"type": "punctuation", "attaches_to": "previous", "alternatives": [{"content": ","}]},
                {"type": "word", "alternatives": [{"content": "world"}]},
                {"type": "punctuation", "attaches_to": "previous", "alternatives": [{"content": "!"}]}
              ]
            }
            """.trimIndent()
        assertEquals("Hello, world!", CloudVoiceAdapters.parseSttResponse(CloudProvider.Speechmatics, transcriptJson))

        val tts = CloudVoiceAdapters.buildTtsRequest(CloudProvider.Speechmatics, cfg, "Hi", 1.0f, Locale.UK)
        assertEquals("https://preview.tts.speechmatics.com/generate/theo", tts.http.url)
        assertEquals("Bearer sm-key", tts.http.headers["Authorization"])
        assertEquals("wav", tts.fileExtension)
        assertEquals("Hi", JSONObject(String(tts.http.body!!, Charsets.UTF_8)).getString("text"))
    }

    @Test
    fun cartesiaSttAndTtsMatchSpec() {
        val cfg =
            CloudProvider.Cartesia.defaultConfig().copy(
                apiKey = "ct-key",
                sttModel = "ink-whisper",
                ttsModel = "sonic-3.6",
                ttsVoice = "db6b0ed5-d5d3-463d-ae85-518a07d3c2b4",
            )
        val stt = CloudVoiceAdapters.buildSttRequest(CloudProvider.Cartesia, cfg, samplePcm, Locale.US, boundary = "CT")
        assertEquals("https://api.cartesia.ai/stt", stt.url)
        assertEquals("ct-key", stt.headers["X-API-Key"])
        assertEquals(CARTESIA_API_VERSION, stt.headers["Cartesia-Version"])
        val sttBody = String(stt.body!!, Charsets.UTF_8)
        assertTrue(sttBody.contains("name=\"model\"\r\n\r\nink-whisper"))
        assertTrue(sttBody.contains("name=\"language\"\r\n\r\nen"))
        assertEquals("hello", CloudVoiceAdapters.parseSttResponse(CloudProvider.Cartesia, """{"type":"transcript","text":"hello"}"""))

        val tts = CloudVoiceAdapters.buildTtsRequest(CloudProvider.Cartesia, cfg, "Hello", 0.4f, Locale.US)
        assertEquals("https://api.cartesia.ai/tts/bytes", tts.http.url)
        assertEquals("ct-key", tts.http.headers["X-API-Key"])
        assertEquals(CARTESIA_API_VERSION, tts.http.headers["Cartesia-Version"])
        assertEquals("mp3", tts.fileExtension)
        val ttsJson = JSONObject(String(tts.http.body!!, Charsets.UTF_8))
        assertEquals("sonic-3.6", ttsJson.getString("model_id"))
        assertEquals("Hello", ttsJson.getString("transcript"))
        assertEquals("id", ttsJson.getJSONObject("voice").getString("mode"))
        assertEquals("db6b0ed5-d5d3-463d-ae85-518a07d3c2b4", ttsJson.getJSONObject("voice").getString("id"))
        assertEquals("mp3", ttsJson.getJSONObject("output_format").getString("container"))
        assertEquals(0.6, ttsJson.getJSONObject("generation_config").getDouble("speed"), 0.001)
    }

    @Test
    fun parsesErrorsAndReadinessAcrossProviders() {
        assertEquals("bad key", parseApiError(401, """{"error":{"message":"bad key"}}"""))
        assertEquals("invalid token", parseApiError(401, """{"err_msg":"invalid token"}"""))
        assertEquals("voice missing", parseApiError(400, """{"detail":{"message":"voice missing"}}"""))
        assertEquals("unauthorized", parseApiError(401, """{"detail":"unauthorized"}"""))
        assertEquals("Too many requests: slow down", parseApiError(429, """{"title":"Too many requests","message":"slow down"}"""))

        val defaultCfg = OnlineVoiceConfig()
        assertTrue(defaultCfg.cloudSttReady)
        assertTrue(defaultCfg.cloudTtsReady)

        val deepgramNoKey = defaultCfg.copy(sttProvider = CloudProvider.Deepgram, ttsProvider = CloudProvider.Deepgram)
        assertFalse(deepgramNoKey.cloudSttReady)
        assertFalse(deepgramNoKey.cloudTtsReady)

        val deepgramWithKey = deepgramNoKey.withProviderConfig(CloudProvider.Deepgram) { it.copy(apiKey = "dg-123") }
        assertTrue(deepgramWithKey.cloudSttReady)
        assertTrue(deepgramWithKey.cloudTtsReady)

        assertEquals(TtsMode.Off, TtsMode.fromId("off"))
        assertFalse(defaultCfg.speakWhenTyping)
        assertFalse(defaultCfg.reviewStt)
    }
}
