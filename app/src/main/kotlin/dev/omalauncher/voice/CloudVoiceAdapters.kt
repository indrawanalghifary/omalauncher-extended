package dev.omalauncher.voice

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.Base64
import java.util.Locale

enum class CloudProvider(
    val id: String,
    val label: String,
    val defaultSttBaseUrl: String,
    val defaultTtsBaseUrl: String,
    val defaultSttModel: String,
    val defaultTtsModel: String,
    val defaultTtsVoice: String,
    val requiresApiKey: Boolean,
    val ttsUsesModel: Boolean = true,
    val ttsUsesVoice: Boolean = true,
) {
    OpenAi(
        id = "openai",
        label = "OpenAI-compatible",
        defaultSttBaseUrl = "https://api.openai.com/v1",
        defaultTtsBaseUrl = "https://api.openai.com/v1",
        defaultSttModel = "whisper-1",
        defaultTtsModel = "gpt-4o-mini-tts",
        defaultTtsVoice = "alloy",
        requiresApiKey = false,
    ),
    Deepgram(
        id = "deepgram",
        label = "Deepgram",
        defaultSttBaseUrl = "https://api.deepgram.com/v1",
        defaultTtsBaseUrl = "https://api.deepgram.com/v1",
        defaultSttModel = "nova-3",
        defaultTtsModel = "aura-2-thalia-en",
        defaultTtsVoice = "",
        requiresApiKey = true,
        ttsUsesVoice = false,
    ),
    ElevenLabs(
        id = "elevenlabs",
        label = "ElevenLabs",
        defaultSttBaseUrl = "https://api.elevenlabs.io/v1",
        defaultTtsBaseUrl = "https://api.elevenlabs.io/v1",
        defaultSttModel = "scribe_v2",
        defaultTtsModel = "eleven_multilingual_v2",
        defaultTtsVoice = "JBFqnCBsd6RMkjVDRZzb",
        requiresApiKey = true,
    ),
    Google(
        id = "google",
        label = "Google Cloud",
        defaultSttBaseUrl = "https://speech.googleapis.com/v1",
        defaultTtsBaseUrl = "https://texttospeech.googleapis.com/v1",
        defaultSttModel = "latest_short",
        defaultTtsModel = "",
        defaultTtsVoice = "",
        requiresApiKey = true,
        ttsUsesModel = false,
    ),
    Speechmatics(
        id = "speechmatics",
        label = "Speechmatics",
        defaultSttBaseUrl = "https://eu1.asr.api.speechmatics.com/v2",
        defaultTtsBaseUrl = "https://preview.tts.speechmatics.com",
        defaultSttModel = "enhanced",
        defaultTtsModel = "",
        defaultTtsVoice = "sarah",
        requiresApiKey = true,
        ttsUsesModel = false,
    ),
    Cartesia(
        id = "cartesia",
        label = "Cartesia",
        defaultSttBaseUrl = "https://api.cartesia.ai",
        defaultTtsBaseUrl = "https://api.cartesia.ai",
        defaultSttModel = "ink-whisper",
        defaultTtsModel = "sonic-3.6",
        defaultTtsVoice = "db6b0ed5-d5d3-463d-ae85-518a07d3c2b4",
        requiresApiKey = true,
    ),
    ;

    val hasSharedBaseUrl: Boolean
        get() = defaultSttBaseUrl == defaultTtsBaseUrl

    fun defaultConfig(): ProviderConfig =
        ProviderConfig(
            sttBaseUrl = defaultSttBaseUrl,
            ttsBaseUrl = defaultTtsBaseUrl,
            apiKey = "",
            sttModel = defaultSttModel,
            ttsModel = defaultTtsModel,
            ttsVoice = defaultTtsVoice,
        )

    companion object {
        fun fromId(id: String?): CloudProvider = entries.firstOrNull { it.id == id } ?: OpenAi
    }
}

data class ProviderConfig(
    val sttBaseUrl: String,
    val ttsBaseUrl: String,
    val apiKey: String = "",
    val sttModel: String = "",
    val ttsModel: String = "",
    val ttsVoice: String = "",
)

data class CloudHttpRequest(
    val url: String,
    val method: String = "POST",
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null,
)

data class CloudTtsRequest(
    val http: CloudHttpRequest,
    val fileExtension: String,
    val jsonAudioField: String? = null,
)

internal const val CARTESIA_API_VERSION = "2026-08-14"
internal const val DEFAULT_CLOUD_SAMPLE_RATE = 16_000

internal fun isoLanguage(locale: Locale): String {
    val raw = locale.language.lowercase(Locale.ROOT)
    return when (raw) {
        "in" -> "id"
        "iw" -> "he"
        "ji" -> "yi"
        else -> raw
    }
}

internal fun bcp47Language(locale: Locale): String {
    val lang = isoLanguage(locale)
    val country = locale.country.uppercase(Locale.ROOT)
    return when {
        lang.isBlank() -> "en-US"
        country.isNotBlank() -> "$lang-$country"
        lang == "id" -> "id-ID"
        lang == "en" -> "en-US"
        lang == "es" -> "es-ES"
        lang == "fr" -> "fr-FR"
        lang == "de" -> "de-DE"
        lang == "it" -> "it-IT"
        lang == "pt" -> "pt-BR"
        lang == "ja" -> "ja-JP"
        lang == "ko" -> "ko-KR"
        lang == "zh" -> "cmn-Hans-CN"
        lang == "ru" -> "ru-RU"
        lang == "ar" -> "ar-XA"
        lang == "tr" -> "tr-TR"
        lang == "vi" -> "vi-VN"
        lang == "pl" -> "pl-PL"
        lang == "uk" -> "uk-UA"
        lang == "fa" -> "fa-IR"
        else -> lang
    }
}

internal fun googleVoiceLanguage(
    voiceName: String,
    fallback: Locale,
): String {
    val match = GOOGLE_VOICE_PREFIX.find(voiceName.trim())
    return match?.groupValues?.get(1) ?: bcp47Language(fallback)
}

private val GOOGLE_VOICE_PREFIX = Regex("^([a-z]{2,3}-[A-Z]{2,4}|[a-z]{2,3}-[A-Z][a-z]{3}-[A-Z]{2})-")

internal fun isHttpUrl(url: String): Boolean {
    val normalized = url.trim().trimEnd('/')
    return normalized.startsWith("http://") || normalized.startsWith("https://")
}

internal fun urlEncode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

internal fun parseApiError(
    code: Int,
    body: String,
): String {
    val parsed =
        runCatching {
            val json = JSONObject(body)
            val errorObj = json.optJSONObject("error")
            val detailObj = json.optJSONObject("detail")
            val title = json.optString("title").trim()
            val message = json.optString("message").trim()
            listOf(
                errorObj?.optString("message").orEmpty(),
                json.optString("err_msg"),
                detailObj?.optString("message").orEmpty(),
                if (detailObj == null) json.optString("detail") else "",
                if (title.isNotEmpty() && message.isNotEmpty() && !message.equals(title, ignoreCase = true)) "$title: $message" else message,
                title,
                json.optString("error"),
            ).map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        }.getOrDefault("")
    return parsed.ifBlank { body.trim().take(180).ifBlank { "HTTP $code" } }
}

internal fun wrapWav(
    pcm: ByteArray,
    sampleRate: Int,
    channels: Int,
    bitsPerSample: Int,
): ByteArray {
    val out = ByteArrayOutputStream(44 + pcm.size)
    val byteRate = sampleRate * channels * bitsPerSample / 8
    val blockAlign = channels * bitsPerSample / 8
    val dataSize = pcm.size
    val totalSize = 36 + dataSize
    fun writeAscii(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
    fun writeIntLe(v: Int) {
        out.write(v and 0xFF)
        out.write((v shr 8) and 0xFF)
        out.write((v shr 16) and 0xFF)
        out.write((v shr 24) and 0xFF)
    }
    fun writeShortLe(v: Int) {
        out.write(v and 0xFF)
        out.write((v shr 8) and 0xFF)
    }
    writeAscii("RIFF")
    writeIntLe(totalSize)
    writeAscii("WAVE")
    writeAscii("fmt ")
    writeIntLe(16)
    writeShortLe(1)
    writeShortLe(channels)
    writeIntLe(sampleRate)
    writeIntLe(byteRate)
    writeShortLe(blockAlign)
    writeShortLe(bitsPerSample)
    writeAscii("data")
    writeIntLe(dataSize)
    out.write(pcm)
    return out.toByteArray()
}

internal class MultipartBody(
    val boundary: String = "----OmalauncherVoice${System.nanoTime()}",
) {
    private val out = ByteArrayOutputStream()

    val contentType: String
        get() = "multipart/form-data; boundary=$boundary"

    fun addField(
        name: String,
        value: String,
        contentType: String? = null,
    ): MultipartBody {
        writeAscii("--$boundary\r\n")
        writeAscii("Content-Disposition: form-data; name=\"$name\"\r\n")
        if (contentType != null) {
            writeAscii("Content-Type: $contentType\r\n")
        }
        writeAscii("\r\n")
        out.write(value.toByteArray(Charsets.UTF_8))
        writeAscii("\r\n")
        return this
    }

    fun addFile(
        name: String,
        filename: String,
        contentType: String,
        data: ByteArray,
    ): MultipartBody {
        writeAscii("--$boundary\r\n")
        writeAscii("Content-Disposition: form-data; name=\"$name\"; filename=\"$filename\"\r\n")
        writeAscii("Content-Type: $contentType\r\n\r\n")
        out.write(data)
        writeAscii("\r\n")
        return this
    }

    fun build(): ByteArray {
        val copy = ByteArrayOutputStream(out.size() + boundary.length + 8)
        copy.write(out.toByteArray())
        copy.write("--$boundary--\r\n".toByteArray(Charsets.US_ASCII))
        return copy.toByteArray()
    }

    private fun writeAscii(value: String) {
        out.write(value.toByteArray(Charsets.US_ASCII))
    }
}

internal object CloudVoiceAdapters {
    fun buildSttRequest(
        provider: CloudProvider,
        config: ProviderConfig,
        pcm: ByteArray,
        locale: Locale,
        sampleRate: Int = DEFAULT_CLOUD_SAMPLE_RATE,
        boundary: String = "----OmalauncherVoice${System.nanoTime()}",
    ): CloudHttpRequest {
        val base = config.sttBaseUrl.trim().trimEnd('/').ifBlank { provider.defaultSttBaseUrl }
        val apiKey = config.apiKey.trim()
        val model = config.sttModel.trim().ifBlank { provider.defaultSttModel }
        val lang = isoLanguage(locale)
        return when (provider) {
            CloudProvider.OpenAi -> {
                val url = if (base.endsWith("/audio/transcriptions")) base else "$base/audio/transcriptions"
                val multipart =
                    MultipartBody(boundary)
                        .addField("model", model)
                        .apply { if (lang.isNotBlank()) addField("language", lang) }
                        .addFile("file", "audio.wav", "audio/wav", wrapWav(pcm, sampleRate, 1, 16))
                val headers =
                    buildMap {
                        put("Content-Type", multipart.contentType)
                        if (apiKey.isNotBlank()) put("Authorization", "Bearer $apiKey")
                    }
                CloudHttpRequest(url = url, headers = headers, body = multipart.build())
            }
            CloudProvider.Deepgram -> {
                val url =
                    if (base.endsWith("/listen") || base.contains("/listen?")) {
                        base
                    } else {
                        val params =
                            buildList {
                                if (model.isNotBlank()) add("model=${urlEncode(model)}")
                                if (lang.isNotBlank()) add("language=${urlEncode(lang)}")
                                add("smart_format=true")
                            }
                        "$base/listen?${params.joinToString("&")}"
                    }
                val headers =
                    buildMap {
                        put("Content-Type", "audio/wav")
                        put("Authorization", "Token $apiKey")
                    }
                CloudHttpRequest(url = url, headers = headers, body = wrapWav(pcm, sampleRate, 1, 16))
            }
            CloudProvider.ElevenLabs -> {
                val url = if (base.endsWith("/speech-to-text")) base else "$base/speech-to-text"
                val multipart =
                    MultipartBody(boundary)
                        .addField("model_id", model)
                        .apply { if (lang.isNotBlank()) addField("language_code", lang) }
                        .addFile("file", "audio.wav", "audio/wav", wrapWav(pcm, sampleRate, 1, 16))
                val headers =
                    mapOf(
                        "Content-Type" to multipart.contentType,
                        "xi-api-key" to apiKey,
                    )
                CloudHttpRequest(url = url, headers = headers, body = multipart.build())
            }
            CloudProvider.Google -> {
                val url = if (base.endsWith("/speech:recognize")) base else "$base/speech:recognize"
                val recognitionConfig =
                    JSONObject()
                        .put("encoding", "LINEAR16")
                        .put("sampleRateHertz", sampleRate)
                        .put("languageCode", bcp47Language(locale))
                        .put("enableAutomaticPunctuation", true)
                        .apply { if (model.isNotBlank()) put("model", model) }
                val payload =
                    JSONObject()
                        .put("config", recognitionConfig)
                        .put("audio", JSONObject().put("content", Base64.getEncoder().encodeToString(pcm)))
                        .toString()
                val headers =
                    mapOf(
                        "Content-Type" to "application/json; charset=utf-8",
                        "X-Goog-Api-Key" to apiKey,
                    )
                CloudHttpRequest(url = url, headers = headers, body = payload.toByteArray(Charsets.UTF_8))
            }
            CloudProvider.Speechmatics -> buildSpeechmaticsSubmitRequest(config, pcm, locale, sampleRate, boundary)
            CloudProvider.Cartesia -> {
                val url = if (base.endsWith("/stt")) base else "$base/stt"
                val multipart =
                    MultipartBody(boundary)
                        .addField("model", model)
                        .apply { if (lang.isNotBlank()) addField("language", lang) }
                        .addFile("file", "audio.wav", "audio/wav", wrapWav(pcm, sampleRate, 1, 16))
                val headers =
                    mapOf(
                        "Content-Type" to multipart.contentType,
                        "X-API-Key" to apiKey,
                        "Cartesia-Version" to CARTESIA_API_VERSION,
                    )
                CloudHttpRequest(url = url, headers = headers, body = multipart.build())
            }
        }
    }

    fun buildSpeechmaticsSubmitRequest(
        config: ProviderConfig,
        pcm: ByteArray,
        locale: Locale,
        sampleRate: Int = DEFAULT_CLOUD_SAMPLE_RATE,
        boundary: String = "----OmalauncherVoice${System.nanoTime()}",
    ): CloudHttpRequest {
        val base = speechmaticsBaseUrl(config.sttBaseUrl)
        val model = config.sttModel.trim().ifBlank { CloudProvider.Speechmatics.defaultSttModel }
        val lang = isoLanguage(locale).ifBlank { "en" }
        val jobConfig =
            JSONObject()
                .put("type", "transcription")
                .put(
                    "transcription_config",
                    JSONObject()
                        .put("language", lang)
                        .put("model", model),
                )
                .toString()
        val multipart =
            MultipartBody(boundary)
                .addField("config", jobConfig, "application/json")
                .addFile("data_file", "audio.wav", "audio/wav", wrapWav(pcm, sampleRate, 1, 16))
        val headers =
            mapOf(
                "Content-Type" to multipart.contentType,
                "Authorization" to "Bearer ${config.apiKey.trim()}",
            )
        return CloudHttpRequest(url = "$base/jobs", headers = headers, body = multipart.build())
    }

    fun buildSpeechmaticsPollRequest(
        config: ProviderConfig,
        jobId: String,
    ): CloudHttpRequest =
        CloudHttpRequest(
            url = "${speechmaticsBaseUrl(config.sttBaseUrl)}/jobs/${urlEncode(jobId)}",
            method = "GET",
            headers = mapOf("Authorization" to "Bearer ${config.apiKey.trim()}"),
        )

    fun buildSpeechmaticsTranscriptRequest(
        config: ProviderConfig,
        jobId: String,
    ): CloudHttpRequest =
        CloudHttpRequest(
            url = "${speechmaticsBaseUrl(config.sttBaseUrl)}/jobs/${urlEncode(jobId)}/transcript?format=json-v2",
            method = "GET",
            headers = mapOf("Authorization" to "Bearer ${config.apiKey.trim()}"),
        )

    fun speechmaticsBaseUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim().trimEnd('/').ifBlank { CloudProvider.Speechmatics.defaultSttBaseUrl }
        return if (trimmed.endsWith("/jobs")) trimmed.removeSuffix("/jobs") else trimmed
    }

    fun parseSpeechmaticsJobId(body: String): String =
        JSONObject(body).optString("id").trim()

    fun parseSpeechmaticsJobStatus(body: String): String =
        JSONObject(body).optJSONObject("job")?.optString("status").orEmpty().trim().lowercase(Locale.ROOT)

    fun parseSttResponse(
        provider: CloudProvider,
        body: String,
    ): String {
        val json = JSONObject(body)
        return when (provider) {
            CloudProvider.OpenAi,
            CloudProvider.ElevenLabs,
            CloudProvider.Cartesia,
            -> json.optString("text").trim()
            CloudProvider.Deepgram -> {
                val channels = json.optJSONObject("results")?.optJSONArray("channels") ?: return ""
                val firstChannel = channels.optJSONObject(0) ?: return ""
                val firstAlt = firstChannel.optJSONArray("alternatives")?.optJSONObject(0) ?: return ""
                firstAlt.optString("transcript").trim()
            }
            CloudProvider.Google -> {
                val results = json.optJSONArray("results") ?: return ""
                buildString {
                    for (i in 0 until results.length()) {
                        val transcript =
                            results
                                .optJSONObject(i)
                                ?.optJSONArray("alternatives")
                                ?.optJSONObject(0)
                                ?.optString("transcript")
                                .orEmpty()
                                .trim()
                        if (transcript.isNotEmpty()) {
                            if (isNotEmpty()) append(' ')
                            append(transcript)
                        }
                    }
                }.trim()
            }
            CloudProvider.Speechmatics -> parseSpeechmaticsTranscript(json)
        }
    }

    private fun parseSpeechmaticsTranscript(json: JSONObject): String {
        val results = json.optJSONArray("results") ?: return ""
        val out = StringBuilder()
        var attachNext = false
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val content =
                item
                    .optJSONArray("alternatives")
                    ?.optJSONObject(0)
                    ?.optString("content")
                    .orEmpty()
            if (content.isEmpty()) continue
            val type = item.optString("type")
            val attachesTo = item.optString("attaches_to")
            val attachPrev = type == "punctuation" && (attachesTo == "previous" || attachesTo == "both")
            if (out.isNotEmpty() && !attachPrev && !attachNext) {
                out.append(' ')
            }
            out.append(content)
            attachNext = type == "punctuation" && (attachesTo == "next" || attachesTo == "both")
        }
        return out.toString().trim()
    }

    fun buildTtsRequest(
        provider: CloudProvider,
        config: ProviderConfig,
        text: String,
        speed: Float,
        locale: Locale,
    ): CloudTtsRequest {
        val base = config.ttsBaseUrl.trim().trimEnd('/').ifBlank { provider.defaultTtsBaseUrl }
        val apiKey = config.apiKey.trim()
        val model = config.ttsModel.trim().ifBlank { provider.defaultTtsModel }
        val voice = config.ttsVoice.trim().ifBlank { provider.defaultTtsVoice }
        val lang = isoLanguage(locale)
        return when (provider) {
            CloudProvider.OpenAi -> {
                val url = if (base.endsWith("/audio/speech")) base else "$base/audio/speech"
                val payload =
                    JSONObject()
                        .put("model", model)
                        .put("voice", voice)
                        .put("input", text)
                        .put("speed", speed.toDouble().coerceIn(0.25, 4.0))
                        .toString()
                val headers =
                    buildMap {
                        put("Content-Type", "application/json")
                        put("Accept", "audio/mpeg")
                        if (apiKey.isNotBlank()) put("Authorization", "Bearer $apiKey")
                    }
                CloudTtsRequest(
                    http = CloudHttpRequest(url = url, headers = headers, body = payload.toByteArray(Charsets.UTF_8)),
                    fileExtension = "mp3",
                )
            }
            CloudProvider.Deepgram -> {
                val url =
                    if (base.endsWith("/speak") || base.contains("/speak?")) {
                        base
                    } else {
                        val isFlux = model.lowercase(Locale.ROOT).startsWith("flux-")
                        val dgBase =
                            when {
                                isFlux && base.endsWith("/v1") -> base.removeSuffix("/v1") + "/v2"
                                !isFlux && base.endsWith("/v2") -> base.removeSuffix("/v2") + "/v1"
                                else -> base
                            }
                        "$dgBase/speak?model=${urlEncode(model)}&encoding=mp3"
                    }
                val payload = JSONObject().put("text", text).toString()
                val headers =
                    mapOf(
                        "Content-Type" to "application/json",
                        "Accept" to "audio/mpeg",
                        "Authorization" to "Token $apiKey",
                    )
                CloudTtsRequest(
                    http = CloudHttpRequest(url = url, headers = headers, body = payload.toByteArray(Charsets.UTF_8)),
                    fileExtension = "mp3",
                )
            }
            CloudProvider.ElevenLabs -> {
                val url =
                    if (base.contains("/text-to-speech/")) {
                        base
                    } else {
                        "$base/text-to-speech/${urlEncode(voice)}?output_format=mp3_44100_128"
                    }
                val payloadJson =
                    JSONObject()
                        .put("text", text)
                        .put("model_id", model)
                if (speed != 1f) {
                    payloadJson.put(
                        "voice_settings",
                        JSONObject().put("speed", speed.toDouble().coerceIn(0.7, 1.2)),
                    )
                }
                val headers =
                    mapOf(
                        "Content-Type" to "application/json",
                        "Accept" to "audio/mpeg",
                        "xi-api-key" to apiKey,
                    )
                CloudTtsRequest(
                    http = CloudHttpRequest(url = url, headers = headers, body = payloadJson.toString().toByteArray(Charsets.UTF_8)),
                    fileExtension = "mp3",
                )
            }
            CloudProvider.Google -> {
                val url = if (base.endsWith("/text:synthesize")) base else "$base/text:synthesize"
                val voiceJson =
                    JSONObject()
                        .put("languageCode", googleVoiceLanguage(voice, locale))
                        .apply { if (voice.isNotBlank()) put("name", voice) }
                val payload =
                    JSONObject()
                        .put("input", JSONObject().put("text", text))
                        .put("voice", voiceJson)
                        .put(
                            "audioConfig",
                            JSONObject()
                                .put("audioEncoding", "MP3")
                                .put("speakingRate", speed.toDouble().coerceIn(0.25, 4.0)),
                        ).toString()
                val headers =
                    mapOf(
                        "Content-Type" to "application/json; charset=utf-8",
                        "X-Goog-Api-Key" to apiKey,
                    )
                CloudTtsRequest(
                    http = CloudHttpRequest(url = url, headers = headers, body = payload.toByteArray(Charsets.UTF_8)),
                    fileExtension = "mp3",
                    jsonAudioField = "audioContent",
                )
            }
            CloudProvider.Speechmatics -> {
                val url = if (base.contains("/generate/")) base else "$base/generate/${urlEncode(voice)}"
                val payload = JSONObject().put("text", text).toString()
                val headers =
                    mapOf(
                        "Content-Type" to "application/json",
                        "Accept" to "audio/wav",
                        "Authorization" to "Bearer $apiKey",
                    )
                CloudTtsRequest(
                    http = CloudHttpRequest(url = url, headers = headers, body = payload.toByteArray(Charsets.UTF_8)),
                    fileExtension = "wav",
                )
            }
            CloudProvider.Cartesia -> {
                val url = if (base.endsWith("/tts/bytes")) base else "$base/tts/bytes"
                val payloadJson =
                    JSONObject()
                        .put("model_id", model)
                        .put("transcript", text)
                        .put("voice", JSONObject().put("mode", "id").put("id", voice))
                        .put(
                            "output_format",
                            JSONObject()
                                .put("container", "mp3")
                                .put("sample_rate", 44_100)
                                .put("bit_rate", 128_000),
                        )
                if (lang.isNotBlank()) {
                    payloadJson.put("language", lang)
                }
                if (speed != 1f) {
                    payloadJson.put(
                        "generation_config",
                        JSONObject().put("speed", speed.toDouble().coerceIn(0.6, 1.5)),
                    )
                }
                val headers =
                    mapOf(
                        "Content-Type" to "application/json",
                        "Accept" to "audio/mpeg",
                        "X-API-Key" to apiKey,
                        "Cartesia-Version" to CARTESIA_API_VERSION,
                    )
                CloudTtsRequest(
                    http = CloudHttpRequest(url = url, headers = headers, body = payloadJson.toString().toByteArray(Charsets.UTF_8)),
                    fileExtension = "mp3",
                )
            }
        }
    }

    fun decodeTtsAudio(
        request: CloudTtsRequest,
        rawResponse: ByteArray,
    ): ByteArray {
        val field = request.jsonAudioField ?: return rawResponse
        val encoded = JSONObject(String(rawResponse, Charsets.UTF_8)).optString(field)
        require(encoded.isNotBlank()) { "empty $field in TTS response" }
        return Base64.getDecoder().decode(encoded)
    }
}
