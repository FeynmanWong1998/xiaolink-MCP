package wtf.mahdi.glassesconnect.agentbridge

import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import wtf.mahdi.glassesconnect.ai.MsbcDecoder
import wtf.mahdi.glassesconnect.protocol.GlassesCommands
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.sqrt

/**
 * F6 voice turn, app side: glasses wake-up -> capture the AIVS voice channel -> silence stop ->
 * signed webhook POST. The answer is spoken by the existing `glasses_speak` MCP tool; this class
 * only listens and sends and never waits for a reply.
 *
 * States: Idle -> (wake while voiceAssistant=agent) Listening -> (silence > voiceSilenceMs or
 * total > voiceMaxSeconds) Thinking -> POST -> Idle.
 *
 * Listening drives AivsStatus Listening (voice 2, tts 0) and appends the decoded 16 kHz mono
 * s16le PCM to a WAV file with a standard 44-byte header; the RIFF/data sizes are back-filled
 * when the turn ends. Thinking drives AivsStatus Thinking (voice 3 standby, tts 2 thinking),
 * builds the JSON body and POSTs it with OkHttp (fire-and-forget, 10 s timeout, the outcome is
 * only logged), then reports Idle (0/0).
 *
 * POST contract (frozen):
 *   URL    settings.webhookUrl
 *   header Content-Type: application/json
 *   header X-Webhook-Timestamp: <unix seconds>
 *   header X-Webhook-Signature-V2: hex(hmac_sha256(secret, "<timestamp>" + "." + body))
 *   body   {"type":"voice_turn","audio_b64":"<WAV base64>","duration_ms":N,"ts":N}
 *
 * The MCP server is untouched: commands reach the glasses only through [sendToGlasses]
 * (GlassesController.send), and the `glasses_speak` tool keeps its own playback path.
 */
class VoiceTurn(
    /** Read at the start and at the end of each turn, so changed settings apply immediately. */
    private val config: () -> Config,
    private val sendToGlasses: (ByteArray) -> Unit,
    /** Fresh destination for the next WAV (cacheDir), called once per turn. */
    private val wavFile: () -> File,
    private val log: (String) -> Unit,
) {
    /** Settings snapshot of one turn (BridgeSettings: webhookUrl, webhookSecret, voiceSilenceMs, voiceMaxSeconds). */
    data class Config(
        val webhookUrl: String = "",
        val webhookSecret: String = "",
        val voiceSilenceMs: Int = 1800,
        val voiceMaxSeconds: Int = 30,
    )

    private enum class Phase { Idle, Listening, Thinking }

    /** Single worker for state changes, WAV writes and the POST (packets can queue behind it). */
    private val worker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "agentbridge-voice").apply { isDaemon = true }
    }

    /** One decoder per stream: its synthesis filter keeps state across mSBC frames. */
    private val decoder = MsbcDecoder()

    private val client = OkHttpClient.Builder()
        .connectTimeout(POST_TIMEOUT_S, TimeUnit.SECONDS)
        .writeTimeout(POST_TIMEOUT_S, TimeUnit.SECONDS)
        .readTimeout(POST_TIMEOUT_S, TimeUnit.SECONDS)
        .callTimeout(POST_TIMEOUT_S, TimeUnit.SECONDS)
        .build()

    private var phase = Phase.Idle
    private var out: FileOutputStream? = null
    private var file: File? = null
    private var pcmBytes = 0L
    private var startedAt = 0L
    /** Start of the trailing silence: the wake time, then the time of the last voiced packet. */
    private var lastVoiceAt = 0L
    /** True once a packet above [VOICE_RMS] was heard in this turn. */
    private var heard = false
    private var watchdog: ScheduledFuture<*>? = null

    /** Glasses reported an AIVS wake-up: they are already streaming the microphone. */
    fun onWake() = worker.execute {
        if (phase == Phase.Thinking) {
            log("Voice: wake ignored (thinking)")
            return@execute
        }
        startTurn()
    }

    /**
     * Voice channel packet (VoiceMassData). Only cmd 2 (DATA) with massType 1 (FIRST_VOICE) or
     * 2 (FOLLOW_VOICE) carries the question; the payload after the 12-byte header is mSBC.
     */
    fun onVoice(data: ByteArray) {
        if (data.size <= VOICE_HEADER || data[1].toInt() != 2) return
        val type = ((data[4].toInt() and 255) shl 8) or (data[5].toInt() and 255)
        if (type != 1 && type != 2) return
        worker.execute {
            if (phase != Phase.Listening) return@execute
            val pcm = decoder.decode(data.copyOfRange(VOICE_HEADER, data.size))
            if (pcm.isNotEmpty()) appendPcm(pcm)
        }
    }

    /** Stops the worker and drops an in-flight capture (agent bridge stopped). */
    fun stop() {
        runCatching {
            worker.execute {
                watchdog?.cancel(false)
                watchdog = null
                closeWav()?.delete()
                phase = Phase.Idle
            }
        }
        worker.shutdown()
        runCatching { client.dispatcher.executorService.shutdown() }
        runCatching { client.connectionPool.evictAll() }
    }

    // --------------------------------------------------------------- listening

    private fun startTurn() {
        watchdog?.cancel(false)
        watchdog = null
        closeWav()?.delete()
        decoder.reset()
        val next = wavFile()
        val stream = runCatching { FileOutputStream(next) }.getOrElse {
            log("Voice: cannot create ${next.name}: ${it.message}")
            returnToIdle()
            return
        }
        runCatching { stream.write(wavHeader(0)) }.onFailure {
            log("Voice: WAV header write failed: ${it.message}")
        }
        file = next
        out = stream
        pcmBytes = 0
        heard = false
        val now = System.currentTimeMillis()
        startedAt = now
        lastVoiceAt = now
        phase = Phase.Listening
        sendToGlasses(GlassesCommands.aivsStatus(2, 0))
        watchdog = worker.scheduleWithFixedDelay(Runnable { checkTimeout() }, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS)
        log("Voice: listening")
    }

    private fun appendPcm(pcm: ByteArray) {
        val stream = out ?: return
        val wrote = runCatching { stream.write(pcm) }.isSuccess
        if (!wrote) {
            log("Voice: WAV write failed")
            return
        }
        pcmBytes += pcm.size
        val level = rms(pcm)
        if (level >= VOICE_RMS) {
            heard = true
            lastVoiceAt = System.currentTimeMillis()
        }
        if (pcmBytes == pcm.size.toLong()) log("Voice: first PCM ${pcm.size} B, rms=${level.toInt()}")
    }

    private fun checkTimeout() {
        if (phase != Phase.Listening) return
        val cfg = config()
        val now = System.currentTimeMillis()
        val silenceMs = cfg.voiceSilenceMs.coerceAtLeast(0).toLong()
        val maxMs = cfg.voiceMaxSeconds.coerceAtLeast(1) * 1000L
        // Before the first voiced frame give the user a little longer than the trailing silence.
        val quietLimit = if (heard) silenceMs else maxOf(silenceMs, WAKE_GRACE_MS)
        when {
            now - startedAt >= maxMs -> finishTurn("max length ${maxMs} ms")
            now - lastVoiceAt >= quietLimit -> finishTurn(if (heard) "silence ${quietLimit} ms" else "no speech in ${quietLimit} ms")
        }
    }

    private fun finishTurn(reason: String) {
        if (phase != Phase.Listening) return
        watchdog?.cancel(false)
        watchdog = null
        sendToGlasses(GlassesCommands.aivsStopCapture())
        val wav = closeWav()
        val dataBytes = pcmBytes
        pcmBytes = 0
        val durationMs = dataBytes / PCM_BYTES_PER_MS
        log("Voice: turn ended ($reason): ${durationMs} ms, $dataBytes B PCM")
        if (wav == null || !wav.exists() || wav.length() <= WAV_HEADER) {
            wav?.delete()
            log("Voice: nothing heard; nothing to send")
            returnToIdle()
            return
        }
        phase = Phase.Thinking
        sendToGlasses(GlassesCommands.aivsStatus(3, 2))
        postTurn(config(), wav, durationMs)
        wav.delete()
        returnToIdle()
    }

    private fun returnToIdle() {
        phase = Phase.Idle
        sendToGlasses(GlassesCommands.aivsStatus(0, 0))
    }

    // ------------------------------------------------------------------- WAV

    /** An incomplete WAV (header-only) is removed; otherwise the sizes are back-filled at offset 0. */
    private fun closeWav(): File? {
        val stream = out
        out = null
        if (stream != null) runCatching { stream.close() }.onFailure { log("Voice: WAV close failed: ${it.message}") }
        val target = file
        file = null
        if (target == null) return null
        if (pcmBytes <= 0) return target
        val size = pcmBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        runCatching {
            RandomAccessFile(target, "rw").use { raf ->
                raf.seek(0)
                raf.write(wavHeader(size))
            }
        }.onFailure { log("Voice: WAV header back-fill failed: ${it.message}") }
        return target
    }

    /** Standard 44-byte RIFF/WAVE header: PCM, mono, 16 kHz, 16-bit little endian. */
    private fun wavHeader(dataSize: Int): ByteArray {
        val header = ByteArray(WAV_HEADER)
        val b = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray(Charsets.US_ASCII))
        b.putInt(36 + dataSize)
        b.put("WAVE".toByteArray(Charsets.US_ASCII))
        b.put("fmt ".toByteArray(Charsets.US_ASCII))
        b.putInt(16) // fmt chunk size
        b.putShort(1.toShort()) // PCM
        b.putShort(1.toShort()) // mono
        b.putInt(SAMPLE_RATE)
        b.putInt(SAMPLE_RATE * 2) // byte rate: 16 kHz * 2 B
        b.putShort(2.toShort()) // block align
        b.putShort(16.toShort()) // bits per sample
        b.put("data".toByteArray(Charsets.US_ASCII))
        b.putInt(dataSize)
        return header
    }

    /** RMS of 16-bit little-endian mono samples; speech is well above [VOICE_RMS], silence near 0. */
    private fun rms(pcm: ByteArray): Double {
        val samples = pcm.size / 2
        if (samples == 0) return 0.0
        var sum = 0.0
        for (i in 0 until samples) {
            val lo = pcm[i * 2].toInt() and 255
            val hi = pcm[i * 2 + 1].toInt()
            val s = (lo or (hi shl 8)).toShort().toInt()
            sum += s.toDouble() * s
        }
        return sqrt(sum / samples)
    }

    // ------------------------------------------------------------------ POST

    private fun postTurn(cfg: Config, wav: File, durationMs: Long) {
        val url = cfg.webhookUrl.trim()
        if (url.isEmpty()) {
            log("Voice: webhookUrl is not set; turn dropped")
            return
        }
        val wavBytes = runCatching { wav.readBytes() }.getOrElse {
            log("Voice: cannot read ${wav.name}: ${it.message}")
            return
        }
        val ts = System.currentTimeMillis() / 1000L
        val body = buildString {
            append("{\"type\":\"voice_turn\",\"audio_b64\":\"")
            append(Base64.encodeToString(wavBytes, Base64.NO_WRAP))
            append("\",\"duration_ms\":")
            append(durationMs)
            append(",\"ts\":")
            append(ts)
            append('}')
        }
        val secret = cfg.webhookSecret
        val signature = if (secret.isEmpty()) {
            log("Voice: webhookSecret is empty; the signature header will not verify")
            ""
        } else {
            hmacSha256Hex(secret, "$ts.$body")
        }
        val request = try {
            Request.Builder()
                .url(url)
                .header("Content-Type", "application/json")
                .header("X-Webhook-Timestamp", ts.toString())
                .header("X-Webhook-Signature-V2", signature)
                .post(body.toByteArray(Charsets.UTF_8).toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (e: Exception) {
            log("Voice: invalid webhookUrl '$url': ${e.message}")
            return
        }
        val started = System.currentTimeMillis()
        try {
            client.newCall(request).execute().use { response ->
                val text = runCatching { response.body?.string() }.getOrNull().orEmpty().trim()
                log(
                    "Voice: POST ${request.url} -> HTTP ${response.code} in ${System.currentTimeMillis() - started} ms" +
                        if (text.isEmpty()) "" else ": ${text.take(200)}",
                )
            }
        } catch (e: Exception) {
            log(
                "Voice: POST ${request.url} failed after ${System.currentTimeMillis() - started} ms: " +
                    (e.message ?: e.javaClass.simpleName),
            )
        }
    }

    private fun hmacSha256Hex(secret: String, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** VoiceMassData header: b0 cmd, b1 cmd=2 DATA, b2..b3, b4..b5 massType, b6..b9, b10..b11; payload after. */
        const val VOICE_HEADER = 12
        const val SAMPLE_RATE = 16000
        const val WAV_HEADER = 44
        /** 16 kHz mono s16le = 32000 B/s = 32 B per ms. */
        const val PCM_BYTES_PER_MS = 32L
        /** PCM RMS above this counts as voiced audio. */
        const val VOICE_RMS = 400.0
        /** Grace before the first voiced frame, so a slow start does not end the turn. */
        const val WAKE_GRACE_MS = 5_000L
        const val TICK_MS = 100L
        const val POST_TIMEOUT_S = 10L
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }
}
