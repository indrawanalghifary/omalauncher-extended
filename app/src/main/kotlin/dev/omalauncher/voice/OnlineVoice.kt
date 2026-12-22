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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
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
    ;

    companion object {
        fun fromId(id: String?): TtsMode = entries.firstOrNull { it.id == id } ?: Auto
    }
}

data class OnlineVoiceConfig(
    val sttMode: SttMode = SttMode.Auto,
    val ttsMode: TtsMode = TtsMode.Auto,
    val baseUrl: String = DEFAULT_BASE_URL,
    val apiKey: String = "",
    val sttModel: String = DEFAULT_STT_MODEL,
    val ttsModel: String = DEFAULT_TTS_MODEL,
    val ttsVoice: String = DEFAULT_TTS_VOICE,
) {
    private val normalizedBase: String
        get() = baseUrl.trim().trimEnd('/')

    val cloudSttReady: Boolean
        get() = normalizedBase.startsWith("http://") || normalizedBase.startsWith("https://")

    val cloudTtsReady: Boolean
        get() = normalizedBase.startsWith("http://") || normalizedBase.startsWith("https://")

    fun sttEndpoint(): String =
        if (normalizedBase.endsWith("/audio/transcriptions")) normalizedBase else "$normalizedBase/audio/transcriptions"

    fun ttsEndpoint(): String =
        if (normalizedBase.endsWith("/audio/speech")) normalizedBase else "$normalizedBase/audio/speech"

    companion object {
        const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
        const val DEFAULT_STT_MODEL = "whisper-1"
        const val DEFAULT_TTS_MODEL = "gpt-4o-mini-tts"
        const val DEFAULT_TTS_VOICE = "alloy"
    }
}

object OnlineVoiceStore {
    private const val PREFS = "omalauncher_voice_online"
    private const val KEY_STT_MODE = "stt_mode"
    private const val KEY_TTS_MODE = "tts_mode"
    private const val KEY_BASE_URL = "base_url"
    private const val KEY_API_KEY = "api_key"
    private const val KEY_STT_MODEL = "stt_model"
    private const val KEY_TTS_MODEL = "tts_model"
    private const val KEY_TTS_VOICE = "tts_voice"

    @Volatile
    private var cached: OnlineVoiceConfig? = null

    private var version by mutableIntStateOf(0)

    fun get(context: Context): OnlineVoiceConfig {
        if (version >= 0) cached?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return OnlineVoiceConfig(
            sttMode = SttMode.fromId(prefs.getString(KEY_STT_MODE, null)),
            ttsMode = TtsMode.fromId(prefs.getString(KEY_TTS_MODE, null)),
            baseUrl = prefs.getString(KEY_BASE_URL, OnlineVoiceConfig.DEFAULT_BASE_URL).orEmpty().ifBlank { OnlineVoiceConfig.DEFAULT_BASE_URL },
            apiKey = prefs.getString(KEY_API_KEY, "").orEmpty(),
            sttModel = prefs.getString(KEY_STT_MODEL, OnlineVoiceConfig.DEFAULT_STT_MODEL).orEmpty().ifBlank { OnlineVoiceConfig.DEFAULT_STT_MODEL },
            ttsModel = prefs.getString(KEY_TTS_MODEL, OnlineVoiceConfig.DEFAULT_TTS_MODEL).orEmpty().ifBlank { OnlineVoiceConfig.DEFAULT_TTS_MODEL },
            ttsVoice = prefs.getString(KEY_TTS_VOICE, OnlineVoiceConfig.DEFAULT_TTS_VOICE).orEmpty().ifBlank { OnlineVoiceConfig.DEFAULT_TTS_VOICE },
        ).also { cached = it }
    }

    fun update(
        context: Context,
        transform: (OnlineVoiceConfig) -> OnlineVoiceConfig,
    ): OnlineVoiceConfig {
        val next = transform(get(context))
        cached = next
        version++
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_STT_MODE, next.sttMode.id)
            .putString(KEY_TTS_MODE, next.ttsMode.id)
            .putString(KEY_BASE_URL, next.baseUrl.trim())
            .putString(KEY_API_KEY, next.apiKey.trim())
            .putString(KEY_STT_MODEL, next.sttModel.trim())
            .putString(KEY_TTS_MODEL, next.ttsModel.trim())
            .putString(KEY_TTS_VOICE, next.ttsVoice.trim())
            .apply()
        return next
    }
}

internal fun isoLanguage(locale: Locale): String {
    val raw = locale.language.lowercase(Locale.ROOT)
    return when (raw) {
        "in" -> "id"
        "iw" -> "he"
        "ji" -> "yi"
        else -> raw
    }
}

internal fun parseApiError(
    code: Int,
    body: String,
): String {
    val msg = runCatching { JSONObject(body).optJSONObject("error")?.optString("message").orEmpty() }.getOrDefault("")
    return msg.ifBlank { body.take(180).ifBlank { "HTTP $code" } }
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
        val boundary = "----OmalauncherVoice${System.nanoTime()}"
        val wav = wrapWav(pcm, RATE, 1, 16)
        val lang = isoLanguage(locale)
        var conn: HttpURLConnection? = null
        try {
            conn =
                (URL(config.sttEndpoint()).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 15_000
                    readTimeout = 60_000
                    setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                    if (config.apiKey.isNotBlank()) {
                        setRequestProperty("Authorization", "Bearer ${config.apiKey.trim()}")
                    }
                }
            connection = conn
            DataOutputStream(conn.outputStream).use { out ->
                writeField(out, boundary, "model", config.sttModel.trim().ifBlank { OnlineVoiceConfig.DEFAULT_STT_MODEL })
                if (lang.isNotBlank()) {
                    writeField(out, boundary, "language", lang)
                }
                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\n")
                out.writeBytes("Content-Type: audio/wav\r\n\r\n")
                out.write(wav)
                out.writeBytes("\r\n--$boundary--\r\n")
                out.flush()
            }
            if (cancelled.get()) return
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                postEnd(parseApiError(code, body))
                return
            }
            val text = JSONObject(body).optString("text").trim()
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
            conn?.disconnect()
        }
    }

    private fun writeField(
        out: DataOutputStream,
        boundary: String,
        name: String,
        value: String,
    ) {
        out.writeBytes("--$boundary\r\n")
        out.writeBytes("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
        out.write(value.toByteArray(Charsets.UTF_8))
        out.writeBytes("\r\n")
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

    private fun wrapWav(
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

    private companion object {
        const val RATE = 16_000
        const val FRAME_BYTES = 3_200
        const val SPEECH_RMS = 0.03f
        const val MAX_PCM_BYTES = RATE * 2 * 120
    }
}

internal class CloudTts(
    private val context: Context,
    private val chunk: () -> Unit,
    private val done: () -> Unit,
    private val failed: () -> Unit,
) {
    private val executor = Executors.newSingleThreadExecutor()
    private val generation = AtomicInteger(0)
    @Volatile
    private var player: MediaPlayer? = null
    @Volatile
    private var connection: HttpURLConnection? = null
    private val tempCounter = AtomicInteger(0)

    fun say(
        text: String,
        config: OnlineVoiceConfig,
        speed: Float,
    ) {
        val gen = generation.get()
        executor.execute {
            if (gen != generation.get()) return@execute
            synthesizeAndPlay(text, config, speed, gen)
        }
    }

    fun stop() {
        generation.incrementAndGet()
        connection?.let { conn -> runCatching { conn.disconnect() } }
        player?.let { mp ->
            runCatching {
                if (mp.isPlaying) mp.stop()
                mp.release()
            }
        }
        player = null
    }

    private fun synthesizeAndPlay(
        text: String,
        config: OnlineVoiceConfig,
        speed: Float,
        gen: Int,
    ) {
        val file = File(context.cacheDir, "cloud_tts_${tempCounter.incrementAndGet()}.mp3")
        var conn: HttpURLConnection? = null
        try {
            val payload =
                JSONObject()
                    .put("model", config.ttsModel.trim().ifBlank { OnlineVoiceConfig.DEFAULT_TTS_MODEL })
                    .put("voice", config.ttsVoice.trim().ifBlank { OnlineVoiceConfig.DEFAULT_TTS_VOICE })
                    .put("input", text)
                    .put("speed", speed.toDouble().coerceIn(0.25, 4.0))
                    .toString()
            conn =
                (URL(config.ttsEndpoint()).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 15_000
                    readTimeout = 60_000
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Accept", "audio/mpeg")
                    if (config.apiKey.isNotBlank()) {
                        setRequestProperty("Authorization", "Bearer ${config.apiKey.trim()}")
                    }
                }
            connection = conn
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            if (gen != generation.get()) {
                file.delete()
                return
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                file.delete()
                failed()
                done()
                return
            }
            conn.inputStream.use { input -> file.outputStream().use { output -> input.copyTo(output) } }
            if (gen != generation.get()) {
                file.delete()
                return
            }
            playFile(file, gen)
        } catch (_: Exception) {
            file.delete()
            if (gen == generation.get()) {
                failed()
                done()
            }
        } finally {
            connection = null
            conn?.disconnect()
        }
    }

    private fun playFile(
        file: File,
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
            chunk()
            mp.start()
            synchronized(lock) {
                while (!finished && gen == generation.get()) {
                    lock.wait(250)
                }
            }
        } catch (_: Exception) {
            if (gen == generation.get()) failed()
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
}
