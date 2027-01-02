package dev.omalauncher.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

enum class SttMode(
    val id: String,
) {
    Auto("auto"),
    AndroidOnline("android_online"),
    Cloud("cloud"),
    ;

    companion object {
        fun fromId(id: String?): SttMode = entries.firstOrNull { it.id == id } ?: Auto
    }
}

enum class TtsMode(
    val id: String,
) {
    Auto("auto"),
    AndroidOnline("android_online"),
    Cloud("cloud"),
    Off("off"),
    ;

    companion object {
        fun fromId(id: String?): TtsMode = entries.firstOrNull { it.id == id } ?: Auto
    }
}

data class OnlineVoiceConfig(
    val sttMode: SttMode = SttMode.Auto,
    val ttsMode: TtsMode = TtsMode.Auto,
    val speakWhenTyping: Boolean = false,
    val reviewStt: Boolean = false,
    val sttProvider: CloudProvider = CloudProvider.OpenAi,
    val ttsProvider: CloudProvider = CloudProvider.OpenAi,
    val providers: Map<CloudProvider, ProviderConfig> = defaultProviders(),
) {
    fun configFor(provider: CloudProvider): ProviderConfig = providers[provider] ?: provider.defaultConfig()

    val sttConfig: ProviderConfig
        get() = configFor(sttProvider)

    val ttsConfig: ProviderConfig
        get() = configFor(ttsProvider)

    val cloudSttReady: Boolean
        get() = isHttpUrl(sttConfig.sttBaseUrl) && (!sttProvider.requiresApiKey || sttConfig.apiKey.isNotBlank())

    val cloudTtsReady: Boolean
        get() = isHttpUrl(ttsConfig.ttsBaseUrl) && (!ttsProvider.requiresApiKey || ttsConfig.apiKey.isNotBlank())

    fun withProviderConfig(
        provider: CloudProvider,
        transform: (ProviderConfig) -> ProviderConfig,
    ): OnlineVoiceConfig = copy(providers = providers + (provider to transform(configFor(provider))))

    companion object {
        fun defaultProviders(): Map<CloudProvider, ProviderConfig> = CloudProvider.entries.associateWith { it.defaultConfig() }
    }
}

object OnlineVoiceStore {
    private const val PREFS = "omalauncher_voice_online"
    private const val KEY_STT_MODE = "stt_mode"
    private const val KEY_TTS_MODE = "tts_mode"
    private const val KEY_SPEAK_WHEN_TYPING = "speak_when_typing"
    private const val KEY_REVIEW_STT = "review_stt"
    private const val KEY_STT_PROVIDER = "stt_provider"
    private const val KEY_TTS_PROVIDER = "tts_provider"
    private const val KEY_BASE_URL = "base_url"
    private const val KEY_API_KEY = "api_key"
    private const val KEY_STT_MODEL = "stt_model"
    private const val KEY_TTS_MODEL = "tts_model"
    private const val KEY_TTS_VOICE = "tts_voice"

    @Volatile
    private var cached: OnlineVoiceConfig? = null

    private var version by mutableIntStateOf(0)

    private fun prefKey(
        provider: CloudProvider,
        field: String,
    ): String = "provider_${provider.id}_$field"

    fun get(context: Context): OnlineVoiceConfig {
        if (version >= 0) cached?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val providers =
            CloudProvider.entries.associateWith { provider ->
                val legacyBase = if (provider == CloudProvider.OpenAi) prefs.getString(KEY_BASE_URL, null) else null
                val legacyKey = if (provider == CloudProvider.OpenAi) prefs.getString(KEY_API_KEY, null) else null
                val legacySttModel = if (provider == CloudProvider.OpenAi) prefs.getString(KEY_STT_MODEL, null) else null
                val legacyTtsModel = if (provider == CloudProvider.OpenAi) prefs.getString(KEY_TTS_MODEL, null) else null
                val legacyTtsVoice = if (provider == CloudProvider.OpenAi) prefs.getString(KEY_TTS_VOICE, null) else null
                ProviderConfig(
                    sttBaseUrl = prefs.getString(prefKey(provider, "stt_url"), legacyBase).orEmpty().ifBlank { provider.defaultSttBaseUrl },
                    ttsBaseUrl = prefs.getString(prefKey(provider, "tts_url"), legacyBase).orEmpty().ifBlank { provider.defaultTtsBaseUrl },
                    apiKey = prefs.getString(prefKey(provider, "api_key"), legacyKey).orEmpty(),
                    sttModel = prefs.getString(prefKey(provider, "stt_model"), legacySttModel).orEmpty().ifBlank { provider.defaultSttModel },
                    ttsModel = prefs.getString(prefKey(provider, "tts_model"), legacyTtsModel).orEmpty().ifBlank { provider.defaultTtsModel },
                    ttsVoice = prefs.getString(prefKey(provider, "tts_voice"), legacyTtsVoice).orEmpty().ifBlank { provider.defaultTtsVoice },
                )
            }
        return OnlineVoiceConfig(
            sttMode = SttMode.fromId(prefs.getString(KEY_STT_MODE, null)),
            ttsMode = TtsMode.fromId(prefs.getString(KEY_TTS_MODE, null)),
            speakWhenTyping = prefs.getBoolean(KEY_SPEAK_WHEN_TYPING, false),
            reviewStt = prefs.getBoolean(KEY_REVIEW_STT, false),
            sttProvider = CloudProvider.fromId(prefs.getString(KEY_STT_PROVIDER, null)),
            ttsProvider = CloudProvider.fromId(prefs.getString(KEY_TTS_PROVIDER, null)),
            providers = providers,
        ).also { cached = it }
    }

    fun update(
        context: Context,
        transform: (OnlineVoiceConfig) -> OnlineVoiceConfig,
    ): OnlineVoiceConfig {
        val next = transform(get(context))
        cached = next
        version++
        val editor =
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_STT_MODE, next.sttMode.id)
                .putString(KEY_TTS_MODE, next.ttsMode.id)
                .putBoolean(KEY_SPEAK_WHEN_TYPING, next.speakWhenTyping)
                .putBoolean(KEY_REVIEW_STT, next.reviewStt)
                .putString(KEY_STT_PROVIDER, next.sttProvider.id)
                .putString(KEY_TTS_PROVIDER, next.ttsProvider.id)
        for (provider in CloudProvider.entries) {
            val cfg = next.configFor(provider)
            editor
                .putString(prefKey(provider, "stt_url"), cfg.sttBaseUrl.trim())
                .putString(prefKey(provider, "tts_url"), cfg.ttsBaseUrl.trim())
                .putString(prefKey(provider, "api_key"), cfg.apiKey.trim())
                .putString(prefKey(provider, "stt_model"), cfg.sttModel.trim())
                .putString(prefKey(provider, "tts_model"), cfg.ttsModel.trim())
                .putString(prefKey(provider, "tts_voice"), cfg.ttsVoice.trim())
        }
        val openAi = next.configFor(CloudProvider.OpenAi)
        editor
            .putString(KEY_BASE_URL, openAi.sttBaseUrl.trim())
            .putString(KEY_API_KEY, openAi.apiKey.trim())
            .putString(KEY_STT_MODEL, openAi.sttModel.trim())
            .putString(KEY_TTS_MODEL, openAi.ttsModel.trim())
            .putString(KEY_TTS_VOICE, openAi.ttsVoice.trim())
            .apply()
        return next
    }
}

private data class HttpResult(
    val code: Int,
    val body: ByteArray,
) {
    fun text(): String = String(body, Charsets.UTF_8)
}

private fun executeRequest(
    request: CloudHttpRequest,
    onConnection: (HttpURLConnection?) -> Unit,
): HttpResult {
    var conn: HttpURLConnection? = null
    return try {
        val opened =
            (URL(request.url).openConnection() as HttpURLConnection).apply {
                requestMethod = request.method
                connectTimeout = 15_000
                readTimeout = 60_000
                doOutput = request.body != null
                for ((name, value) in request.headers) {
                    setRequestProperty(name, value)
                }
            }
        conn = opened
        onConnection(opened)
        request.body?.let { payload ->
            opened.outputStream.use { it.write(payload) }
        }
        val code = opened.responseCode
        val stream = if (code in 200..299) opened.inputStream else opened.errorStream
        val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
        HttpResult(code, bytes)
    } finally {
        onConnection(null)
        conn?.disconnect()
    }
}

internal class CloudStt(
    private val context: Context,
    private val config: OnlineVoiceConfig,
    private val locale: Locale,
    private val quietStop: Long?,
    private val waitStop: Long?,
    private val events: Events,
) {
    interface Events {
        fun ready()

        fun level(level: Float)

        fun transcribed(text: String)

        fun ended(error: String?)
    }

    private val main = Handler(Looper.getMainLooper())
    private val recording = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)
    private val eraseFlag = AtomicBoolean(false)
    private var thread: Thread? = null
    @Volatile
    private var connection: HttpURLConnection? = null

    fun start() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            main.post { events.ended("microphone permission required") }
            return
        }
        recording.set(true)
        thread =
            Thread {
                runCapture()
            }.apply {
                isDaemon = true
                name = "cloud-stt"
                start()
            }
    }

    fun stop() {
        recording.set(false)
    }

    fun erase() {
        eraseFlag.set(true)
    }

    fun cancel() {
        cancelled.set(true)
        recording.set(false)
        connection?.let { conn -> runCatching { conn.disconnect() } }
    }

    private fun runCapture() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            postEnd("microphone permission required")
            return
        }
        val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) {
            postEnd("audio recorder unavailable")
            return
        }
        val bufSize = (minBuf * 2).coerceAtLeast(FRAME_BYTES * 2)
        val recorder =
            try {
                AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize)
            } catch (e: SecurityException) {
                postEnd("microphone permission required")
                return
            } catch (e: IllegalArgumentException) {
                postEnd(e.message ?: "audio recorder failed")
                return
            }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            postEnd("audio recorder failed")
            return
        }
        val pcm = ByteArrayOutputStream()
        val buf = ByteArray(FRAME_BYTES)
        var startedAt = System.currentTimeMillis()
        var lastVoiceAt = 0L
        var heardVoice = false
        try {
            recorder.startRecording()
            main.post { if (!cancelled.get()) events.ready() }
            while (recording.get() && !cancelled.get()) {
                if (eraseFlag.getAndSet(false)) {
                    pcm.reset()
                    heardVoice = false
                    lastVoiceAt = 0L
                    startedAt = System.currentTimeMillis()
                }
                val read = recorder.read(buf, 0, buf.size)
                if (read > 0) {
                    pcm.write(buf, 0, read)
                    val rms = computeRms(buf, read)
                    val level = (rms / 0.18f).coerceIn(0f, 1f)
                    main.post { if (!cancelled.get()) events.level(level) }
                    val now = System.currentTimeMillis()
                    if (rms >= SPEECH_RMS) {
                        heardVoice = true
                        lastVoiceAt = now
                    }
                    if (heardVoice && quietStop != null && quietStop > 0L && now - lastVoiceAt >= quietStop) {
                        break
                    }
                    if (!heardVoice && waitStop != null && waitStop > 0L && now - startedAt >= waitStop) {
                        break
                    }
                    if (pcm.size() >= MAX_PCM_BYTES) {
                        break
                    }
                } else if (read < 0) {
                    break
                }
            }
        } catch (e: Exception) {
            if (!cancelled.get()) postEnd(e.message ?: "recording failed")
            return
        } finally {
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
            main.post { events.level(0f) }
        }
        if (cancelled.get()) return
        val audio = pcm.toByteArray()
        if (audio.size < RATE / 2) {
            postEnd(null)
            return
        }
        upload(audio)
    }

    private fun upload(pcm: ByteArray) {
        val provider = config.sttProvider
        val providerCfg = config.sttConfig
        try {
            val text =
                if (provider == CloudProvider.Speechmatics) {
                    transcribeSpeechmatics(providerCfg, pcm) ?: return
                } else {
                    val req = CloudVoiceAdapters.buildSttRequest(provider, providerCfg, pcm, locale, RATE)
                    val res = executeRequest(req) { connection = it }
                    if (cancelled.get()) return
                    if (res.code !in 200..299) {
                        postEnd(parseApiError(res.code, res.text()))
                        return
                    }
                    CloudVoiceAdapters.parseSttResponse(provider, res.text())
                }
            main.post {
                if (!cancelled.get()) {
                    if (text.isNotEmpty()) events.transcribed(text)
                    events.ended(null)
                }
            }
        } catch (e: Exception) {
            if (!cancelled.get()) postEnd(e.message ?: "transcription failed")
        } finally {
            connection = null
        }
    }

    private fun transcribeSpeechmatics(
        providerCfg: ProviderConfig,
        pcm: ByteArray,
    ): String? {
        val submitReq = CloudVoiceAdapters.buildSpeechmaticsSubmitRequest(providerCfg, pcm, locale, RATE)
        val submitRes = executeRequest(submitReq) { connection = it }
        if (cancelled.get()) return null
        if (submitRes.code !in 200..299) {
            postEnd(parseApiError(submitRes.code, submitRes.text()))
            return null
        }
        val jobId = CloudVoiceAdapters.parseSpeechmaticsJobId(submitRes.text())
        if (jobId.isBlank()) {
            postEnd("Speechmatics did not return a job ID")
            return null
        }
        val deadline = System.currentTimeMillis() + SPEECHMATICS_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (cancelled.get()) return null
            val pollReq = CloudVoiceAdapters.buildSpeechmaticsPollRequest(providerCfg, jobId)
            val pollRes = executeRequest(pollReq) { connection = it }
            if (cancelled.get()) return null
            if (pollRes.code !in 200..299) {
                postEnd(parseApiError(pollRes.code, pollRes.text()))
                return null
            }
            when (val status = CloudVoiceAdapters.parseSpeechmaticsJobStatus(pollRes.text())) {
                "done" -> {
                    val transcriptReq = CloudVoiceAdapters.buildSpeechmaticsTranscriptRequest(providerCfg, jobId)
                    val transcriptRes = executeRequest(transcriptReq) { connection = it }
                    if (cancelled.get()) return null
                    if (transcriptRes.code !in 200..299) {
                        postEnd(parseApiError(transcriptRes.code, transcriptRes.text()))
                        return null
                    }
                    return CloudVoiceAdapters.parseSttResponse(CloudProvider.Speechmatics, transcriptRes.text())
                }
                "rejected", "deleted", "expired" -> {
                    postEnd("Speechmatics job $status")
                    return null
                }
                else -> {
                    try {
                        Thread.sleep(SPEECHMATICS_POLL_MS)
                    } catch (_: InterruptedException) {
                        return null
                    }
                }
            }
        }
        postEnd("Speechmatics transcription timed out")
        return null
    }

    private fun postEnd(error: String?) {
        main.post {
            if (!cancelled.get()) events.ended(error)
        }
    }

    private fun computeRms(
        bytes: ByteArray,
        length: Int,
    ): Float {
        val samples = length / 2
        if (samples <= 0) return 0f
        var sum = 0.0
        var i = 0
        while (i + 1 < length) {
            val lo = bytes[i].toInt() and 0xFF
            val hi = bytes[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort() / 32768.0
            sum += sample * sample
            i += 2
        }
        return sqrt(sum / samples).toFloat()
    }

    private companion object {
        const val RATE = DEFAULT_CLOUD_SAMPLE_RATE
        const val FRAME_BYTES = 3_200
        const val SPEECH_RMS = 0.03f
        const val MAX_PCM_BYTES = RATE * 2 * 120
        const val SPEECHMATICS_POLL_MS = 750L
        const val SPEECHMATICS_TIMEOUT_MS = 60_000L
    }
}

internal class CloudTts(
    private val context: Context,
    private val chunk: () -> Unit,
    private val done: () -> Unit,
    private val failed: (String?) -> Unit,
    private val clipStarted: (String, Long) -> Unit = { _, _ -> },
) {
    private sealed interface ClipResult {
        data class Ready(
            val file: File,
        ) : ClipResult

        data class Error(
            val message: String?,
        ) : ClipResult

        data object Cancelled : ClipResult
    }

    private val fetchExecutor = Executors.newSingleThreadExecutor()
    private val playExecutor = Executors.newSingleThreadExecutor()
    private val generation = AtomicInteger(0)
    private val activeConnections = ConcurrentHashMap.newKeySet<HttpURLConnection>()
    private val pendingFiles = ConcurrentHashMap.newKeySet<File>()
    @Volatile
    private var player: MediaPlayer? = null
    private val tempCounter = AtomicInteger(0)

    fun say(
        text: String,
        config: OnlineVoiceConfig,
        speed: Float,
        locale: Locale,
    ) {
        val gen = generation.get()
        val clip = CompletableFuture<ClipResult>()
        fetchExecutor.execute {
            try {
                if (gen != generation.get()) {
                    clip.complete(ClipResult.Cancelled)
                    return@execute
                }
                clip.complete(fetchClip(text, config, speed, locale, gen))
            } finally {
                if (!clip.isDone) clip.complete(ClipResult.Cancelled)
            }
        }
        playExecutor.execute {
            val result =
                try {
                    clip.get()
                } catch (_: Exception) {
                    ClipResult.Cancelled
                }
            if (gen != generation.get()) {
                if (result is ClipResult.Ready) {
                    pendingFiles.remove(result.file)
                    result.file.delete()
                }
                return@execute
            }
            when (result) {
                is ClipResult.Ready -> {
                    pendingFiles.remove(result.file)
                    playFile(result.file, text, gen)
                }
                is ClipResult.Error -> {
                    failed(result.message)
                    done()
                }
                ClipResult.Cancelled -> Unit
            }
        }
    }

    fun stop() {
        generation.incrementAndGet()
        val connections = activeConnections.toList()
        activeConnections.clear()
        connections.forEach { conn -> runCatching { conn.disconnect() } }
        player?.let { mp ->
            runCatching {
                if (mp.isPlaying) mp.stop()
                mp.release()
            }
        }
        player = null
        val files = pendingFiles.toList()
        pendingFiles.clear()
        files.forEach { it.delete() }
    }

    private fun fetchClip(
        text: String,
        config: OnlineVoiceConfig,
        speed: Float,
        locale: Locale,
        gen: Int,
    ): ClipResult {
        val request = CloudVoiceAdapters.buildTtsRequest(config.ttsProvider, config.ttsConfig, text, speed, locale)
        val file = File(context.cacheDir, "cloud_tts_${tempCounter.incrementAndGet()}.${request.fileExtension}")
        var connRef: HttpURLConnection? = null
        return try {
            val res =
                executeRequest(request.http) { conn ->
                    connRef?.let(activeConnections::remove)
                    connRef = conn
                    if (conn != null) {
                        activeConnections.add(conn)
                        if (gen != generation.get()) runCatching { conn.disconnect() }
                    }
                }
            if (gen != generation.get()) {
                file.delete()
                return ClipResult.Cancelled
            }
            if (res.code !in 200..299) {
                val msg = parseApiError(res.code, res.text())
                Log.w(TAG, "${config.ttsProvider.label} TTS failed: $msg")
                file.delete()
                return ClipResult.Error("${config.ttsProvider.label} TTS: $msg")
            }
            val audioBytes = CloudVoiceAdapters.decodeTtsAudio(request, res.body)
            if (audioBytes.isEmpty()) {
                file.delete()
                return ClipResult.Error("${config.ttsProvider.label} TTS returned empty audio")
            }
            if (gen != generation.get()) {
                file.delete()
                return ClipResult.Cancelled
            }
            file.writeBytes(audioBytes)
            pendingFiles.add(file)
            if (gen != generation.get()) {
                pendingFiles.remove(file)
                file.delete()
                return ClipResult.Cancelled
            }
            ClipResult.Ready(file)
        } catch (e: Exception) {
            Log.w(TAG, "${config.ttsProvider.label} TTS error: ${e.message}")
            file.delete()
            if (gen == generation.get()) {
                ClipResult.Error(e.message?.let { "${config.ttsProvider.label} TTS: $it" })
            } else {
                ClipResult.Cancelled
            }
        } finally {
            connRef?.let(activeConnections::remove)
        }
    }

    private fun playFile(
        file: File,
        text: String,
        gen: Int,
    ) {
        val lock = Object()
        var finished = false
        val mp = MediaPlayer()
        player = mp
        try {
            mp.setAudioAttributes(
                AudioAttributes
                    .Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            FileInputStream(file).use { fis -> mp.setDataSource(fis.fd) }
            mp.setOnCompletionListener {
                synchronized(lock) {
                    finished = true
                    lock.notifyAll()
                }
            }
            mp.setOnErrorListener { _, _, _ ->
                synchronized(lock) {
                    finished = true
                    lock.notifyAll()
                }
                true
            }
            mp.prepare()
            if (gen != generation.get()) return
            clipStarted(text, mp.duration.toLong())
            chunk()
            mp.start()
            synchronized(lock) {
                while (!finished && gen == generation.get()) {
                    lock.wait(250)
                }
            }
        } catch (e: Exception) {
            if (gen == generation.get()) failed(e.message)
        } finally {
            runCatching {
                if (mp.isPlaying) mp.stop()
                mp.release()
            }
            if (player === mp) player = null
            file.delete()
            if (gen == generation.get()) done()
        }
    }

    private companion object {
        const val TAG = "cloud-tts"
    }
}
