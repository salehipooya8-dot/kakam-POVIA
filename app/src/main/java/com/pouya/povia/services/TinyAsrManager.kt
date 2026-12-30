package com.pouya.povia.services

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * TinyASR files, downloaded once and unpacked into the app's private storage:
 * en-fa.tzf (Persian + English), silero_vad.onnx (voice detector, MIT), tinylid.bin (language detector).
 */
class TinyAsrModels(ctx: Context) {
    private val dir = File(ctx.filesDir, "tinyasr").apply { mkdirs() }

    private val files = listOf(
        Triple("en-fa.tzf", 25_000_000L, 80),
        Triple("silero_vad.onnx", 500_000L, 10),
        Triple("tinylid.bin", 2_000_000L, 10)
    )
    private val bases = listOf(
        "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/",
        "https://github.com/dkaraush/tinyasr/raw/main/models/"
    )

    fun model() = File(dir, "en-fa.tzf")
    fun vad() = File(dir, "silero_vad.onnx")
    fun lid() = File(dir, "tinylid.bin")
    fun ready() = files.take(2).all { (n, min, _) -> File(dir, n).let { it.exists() && it.length() >= min } }

    private val _status = MutableStateFlow(mapOf("tiny" to ModelStatus(installed = ready())))
    val status: StateFlow<Map<String, ModelStatus>> = _status.asStateFlow()

    private fun set(st: ModelStatus) {
        _status.value = mapOf("tiny" to st)
    }

    private class Counting(s: InputStream) : FilterInputStream(s) {
        var count = 0L
        override fun read(): Int = super.read().also { if (it >= 0) count++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) count += it }
    }

    fun download() {
        if ((_status.value["tiny"]?.progress ?: -1) >= 0) return
        set(ModelStatus(progress = 0))
        Thread {
            try {
                var done = 0
                for ((name, min, weight) in files) {
                    if (File(dir, name).let { it.exists() && it.length() >= min }) { done += weight; set(ModelStatus(progress = done)); continue }
                    var ok = false
                    var last: Exception? = null
                    for (base in bases) {
                        try {
                            fetch(base + name + ".gz", File(dir, name), min) { frac -> set(ModelStatus(progress = (done + weight * frac).toInt().coerceIn(0, 99))) }
                            ok = true
                            break
                        } catch (e: Exception) {
                            last = e
                        }
                    }
                    if (!ok) {
                        if (name == "tinylid.bin") { done += weight; continue }   // optional file
                        throw IOException("دانلود $name ناموفق بود: ${last?.message}")
                    }
                    done += weight
                }
                set(ModelStatus(installed = ready()))
            } catch (e: Exception) {
                set(ModelStatus(error = e.message ?: "دانلود ناموفق بود."))
            }
        }.start()
    }

    private fun fetch(url: String, dest: File, minBytes: Long, onProgress: (Double) -> Unit) {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 20000
        conn.readTimeout = 30000
        conn.connect()
        if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
        val total = conn.contentLengthLong
        val part = File(dest.path + ".part")
        try {
            val counting = Counting(conn.inputStream)
            GZIPInputStream(counting).use { gz ->
                part.outputStream().use { out ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = gz.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (total > 0) onProgress(counting.count.toDouble() / total)
                    }
                }
            }
            if (part.length() < minBytes) throw IOException("فایل ناقص است")
            dest.delete()
            part.renameTo(dest)
        } catch (e: Exception) {
            part.delete()
            throw e
        }
    }
}

/**
 * Offline speech-to-text with Telegram's TinyASR (one model for Persian + English).
 * Records with AudioRecord, ends the recording after about 1.2 s of silence, then decodes the sentence as
 * Persian and as English and hands both transcripts to the assistant, most probable language first
 * (decided by tinylid), so the command parser can pick whichever one makes sense.
 */
class TinyAsrManager(private val ctx: Context, private val listener: SpeechManager.Listener) {

    val models = TinyAsrModels(ctx)
    private val engine = TinyAsrEngine()
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var loaded = false
    private var session: Session? = null

    fun isReady(): Boolean = TinyAsrEngine.available && models.ready()

    fun start() {
        release()
        if (!TinyAsrEngine.available) {
            listener.onFailure("این نسخه‌ی برنامه بدون موتور TinyASR ساخته شده. موتور را روی «خودکار» بگذار.")
            return
        }
        if (!models.ready()) {
            listener.onFailure("مدل TinyASR دانلود نشده. از تنظیمات دانلودش کن.")
            return
        }
        val s = Session()
        session = s
        s.start()
    }

    fun stop() {
        session?.finishNow = true
    }

    fun release() {
        session?.cancelled = true
        session = null
    }

    private inner class Session : Thread("povia-tinyasr") {
        @Volatile var cancelled = false
        @Volatile var finishNow = false

        private fun fail(msg: String) {
            main.post {
                if (session === this) {
                    session = null
                    listener.onFailure(msg)
                }
            }
        }

        private fun open(source: Int, bufSize: Int): AudioRecord? = try {
            AudioRecord(source, SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize)
        } catch (e: Exception) {
            null
        }

        override fun run() {
            var rec: AudioRecord? = null
            try {
                val minBuf = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val bufSize = maxOf(minBuf * 2, 8192)
                for (src in intArrayOf(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC,
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.CAMCORDER
                )) {
                    rec = open(src, bufSize)
                    if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) break
                    rec?.release()
                    rec = null
                }
                if (rec == null) {
                    fail("میکروفون باز نشد. مجوز یا برنامه‌ی دیگری که میکروفون را گرفته بررسی شود.")
                    return
                }
                rec.startRecording()
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    fail("میکروفون شروع نشد.")
                    return
                }

                val frame = ShortArray(FRAME)
                val pcm = ShortArray(SR * (MAX_SPEECH_SEC + 2))
                var len = 0
                var speaking = false
                var loudRun = 0
                var speechStart = 0
                var lastVoice = 0L
                var floor = 0.0
                var calib = 0
                var gotData = false
                val start = SystemClock.elapsedRealtime()
                main.post { if (session === this && !cancelled) listener.onPartial("میکروفون روشن است؛ حرف بزن…") }

                while (!cancelled) {
                    val tick = SystemClock.elapsedRealtime()
                    if (!gotData && tick - start > 2500) {
                        fail("میکروفون هیچ داده‌ای نمی‌فرستد (شاید سیستم یا Honor ضبط را بسته است).")
                        return
                    }
                    if (!speaking && tick - start > NO_SPEECH_TIMEOUT_MS) { fail("صدایی نشنیدم. دوباره تلاش کن."); return }
                    if (tick - start > 30000) break
                    val n = rec.read(frame, 0, frame.size)
                    if (n < 0) { fail("خواندن از میکروفون ناموفق بود."); return }
                    if (n == 0) { Thread.sleep(10); continue }
                    gotData = true
                    if (len + n > pcm.size) break
                    System.arraycopy(frame, 0, pcm, len, n)
                    len += n

                    var sum = 0.0
                    for (i in 0 until n) sum += frame[i].toDouble() * frame[i].toDouble()
                    val rms = sqrt(sum / n)
                    val now = SystemClock.elapsedRealtime()
                    if (calib < CALIBRATION_FRAMES) {
                        floor += rms
                        calib++
                        if (calib == CALIBRATION_FRAMES) floor = maxOf(floor / CALIBRATION_FRAMES, 60.0)
                        continue
                    }
                    val threshold = maxOf(floor * 3.0, 450.0)
                    if (!speaking) {
                        if (rms > threshold) loudRun++ else { loudRun = 0; floor = floor * 0.97 + rms * 0.03 }
                        if (loudRun >= 5) {
                            speaking = true
                            speechStart = maxOf(0, len - loudRun * FRAME - PRE_ROLL)
                            lastVoice = now
                            main.post { if (session === this && !cancelled) listener.onPartial("صدا شنیده شد…") }
                        }
                    } else {
                        if (rms > threshold * 0.6) lastVoice = now
                        if (now - lastVoice >= END_SILENCE_MS) break
                        if (len - speechStart >= SR * MAX_SPEECH_SEC) break
                    }
                    if (finishNow) break
                }
                if (cancelled) return
                if (!speaking) { fail("صدایی تشخیص داده نشد. دوباره تلاش کن."); return }

                val silenceMs = SystemClock.elapsedRealtime() - lastVoice
                try { rec.stop() } catch (e: Exception) { /* ignore */ }
                rec.release()
                rec = null

                val trim = maxOf(0L, silenceMs * 16 - 4800).toInt()
                val end = maxOf(speechStart + 1600, len - trim).coerceAtMost(len)
                val count = maxOf(end - speechStart, MIN_SAMPLES)
                val floats = FloatArray(count)
                var peak = 0f
                for (i in 0 until end - speechStart) {
                    val v = pcm[speechStart + i] / 32768f
                    floats[i] = v
                    peak = maxOf(peak, abs(v))
                }
                if (peak in 0.001f..0.25f) {
                    val gain = minOf(0.6f / peak, 8f)
                    for (i in floats.indices) floats[i] *= gain
                }
                main.post { if (session === this && !cancelled) listener.onPartial("در حال تشخیص…") }

                val alts: List<String>? = synchronized(lock) {
                    if (!loaded) {
                        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
                        if (!engine.load(models.model().absolutePath, models.vad().absolutePath, threads)) {
                            return@synchronized null
                        }
                        if (models.lid().exists()) engine.loadLid(models.lid().absolutePath, models.vad().absolutePath)
                        loaded = true
                    }
                    val first = engine.detect(floats, "fa,en").ifBlank { "fa" }
                    val order = if (first == "en") listOf("en", "fa") else listOf("fa", "en")
                    order.map { engine.transcribe(floats, it) }
                        .map { it.replace(Regex("\\s+"), " ").trim() }
                        .filter { it.length >= 2 }
                        .distinct()
                }
                if (cancelled) return
                if (alts == null) {
                    fail("بارگذاری مدل TinyASR ناموفق بود: ${engine.lastError()}. مدل را دوباره دانلود کن.")
                    return
                }
                if (alts.isEmpty()) { fail("چیزی تشخیص داده نشد. دوباره تلاش کن."); return }
                main.post {
                    if (session === this && !cancelled) {
                        session = null
                        listener.onFinal(alts)
                    }
                }
            } catch (e: OutOfMemoryError) {
                fail("حافظه‌ی گوشی برای TinyASR کافی نیست.")
            } catch (e: Throwable) {
                if (!cancelled) fail("خطا در TinyASR: ${e.message}")
            } finally {
                try { rec?.stop() } catch (e: Exception) { /* ignore */ }
                try { rec?.release() } catch (e: Exception) { /* ignore */ }
            }
        }
    }

    companion object {
        const val SR = 16000
        const val FRAME = 320
        const val CALIBRATION_FRAMES = 15
        const val PRE_ROLL = 6400
        const val MIN_SAMPLES = 20000
        const val MAX_SPEECH_SEC = 15
        /** Pause that ends a sentence (1000..1500 ms). */
        const val END_SILENCE_MS = 1200L
        const val NO_SPEECH_TIMEOUT_MS = 7000L
    }
}
