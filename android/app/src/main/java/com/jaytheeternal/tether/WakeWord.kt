package com.jaytheeternal.tether

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import java.nio.FloatBuffer

/**
 * "Hey Claude", heard on the phone itself with openWakeWord's models on ONNX Runtime. Nothing is
 * recorded or sent: audio goes through three small models in memory, 80 ms at a time, and only
 * "heard it" comes out.
 *
 * Pipeline (as openWakeWord does it): 16 kHz audio in 1280-sample frames -> melspectrogram.onnx
 * (scaled x/10 + 2) -> embedding_model.onnx on the last 76 mel frames -> 96 numbers per frame ->
 * hey_claude.onnx on the last 16 of those -> a score from 0 to 1.
 */
class WakeWord(private val context: Context, private val onHeard: () -> Unit) {
    companion object {
        const val DIR = "wakeword"
        private const val RATE = 16_000
        private const val FRAME = 1280
        private const val COOLDOWN_MS = 2500L
        /** About 5 seconds of exact zeros. */
        private const val SILENT_FRAMES = 60
        private const val PEAK_MS = 10 * 60_000L

        @Volatile var listening = false
            private set
        /** True when Android has been handing Tether only silence for a while (another app has the mic, or Tether lost the right to it). */
        @Volatile var silenced = false
            private set
        /** The highest wake score in the last 10 minutes, and when, so the phone status shows whether it hears anything close. */
        @Volatile var peak = 0f
            private set
        @Volatile var peakAt = 0L
            private set
        /** Frames read since listening started; a count that stops growing means the mic stopped. */
        @Volatile var frames = 0L
            private set

        fun modelsPresent(context: Context): Boolean = runCatching {
            val have = context.assets.list(DIR).orEmpty().toSet()
            have.containsAll(listOf("melspectrogram.onnx", "embedding_model.onnx", "hey_claude.onnx"))
        }.getOrDefault(false)

        fun micAllowed(context: Context) =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        fun canListen(context: Context) = modelsPresent(context) && micAllowed(context) && TetherService.micHeld

        fun whyNot(context: Context): String = when {
            !modelsPresent(context) -> "this build has no Hey Claude model yet."
            !micAllowed(context) -> "the microphone permission is off for Tether."
            !TetherService.micHeld -> "Android only lets Tether use the microphone after the app has been opened since the phone restarted."
            else -> "it's not set to listen right now."
        }
    }

    @Volatile private var running = false
    /** Off while the mic stays open but wakes aren't wanted (charging mode off the charger); skips the models to save battery. */
    @Volatile var active = true
    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "tether-wakeword").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        thread?.interrupt()
        thread = null
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        var feats: WakeFeatures? = null
        var rec: AudioRecord? = null
        try {
            feats = WakeFeatures(context)
            val prefs = Prefs(context)
            val threshold = prefs.wakeThreshold
            // With a personal voice check, listen more closely and let the check turn away other voices.
            val verifier = if (prefs.voiceCheck) Voice.loadVerifier(context) else null
            val base = if (verifier != null) (threshold - Voice.LOWER_BY).coerceAtLeast(0.2f) else threshold

            val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, FRAME * 4))
            if (rec.state != AudioRecord.STATE_INITIALIZED) return
            rec.startRecording()
            listening = true
            frames = 0
            silenced = false

            val pcm = ShortArray(FRAME)
            var lastHeard = 0L
            var lastBlocked = 0L
            var zeroFrames = 0
            var wasActive = true
            while (running) {
                var got = 0
                while (got < FRAME && running) {
                    val n = rec.read(pcm, got, FRAME - got)
                    if (n <= 0) return
                    got += n
                }
                frames++
                // Android hands a silenced recorder exact zeros; real rooms are never that quiet.
                if (pcm.all { it.toInt() == 0 }) zeroFrames++ else zeroFrames = 0
                silenced = zeroFrames >= SILENT_FRAMES
                if (!active) { wasActive = false; continue }
                if (!wasActive) { feats.reset(); wasActive = true }
                val x = feats.push(pcm) ?: continue
                val score = feats.score(x)
                val now = System.currentTimeMillis()
                if (score >= peak || now - peakAt > PEAK_MS) { peak = score; peakAt = now }
                if (score >= base && now - lastHeard > COOLDOWN_MS) {
                    // The check only lets the closer listening through for the owner's voice. A wake the model is sure of
                    // on its own always counts, so the check can never make Hey Claude worse than without it.
                    if (score < threshold && verifier != null && verifier.prob(x) < verifier.cutoff) {
                        if (now - lastBlocked > COOLDOWN_MS) { lastBlocked = now; prefs.wakeBlocked = prefs.wakeBlocked + 1 }
                        continue
                    }
                    lastHeard = now
                    runCatching { onHeard() }
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            Prefs(context).lastStatus = "Hey Claude stopped: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            listening = false
            silenced = false
            runCatching { rec?.stop() }
            rec?.release()
            feats?.close()
        }
    }
}

/**
 * openWakeWord's pipeline, one 80 ms frame at a time: 16 kHz audio in 1280-sample frames ->
 * melspectrogram.onnx (scaled x/10 + 2) -> embedding_model.onnx on the last 76 mel frames ->
 * 96 numbers per frame. [push] returns the last [span] embeddings as one window once there are
 * enough, and [score] runs hey_claude.onnx on it. Used live and for the "Learn my voice" clips.
 */
class WakeFeatures(context: Context) : AutoCloseable {
    private companion object {
        const val FRAME = 1280
        const val MEL_CONTEXT = 160 * 3
        const val MEL_WINDOW = 76
        const val EMBEDDINGS = 16
    }

    private val env = OrtEnvironment.getEnvironment()
    private val opts = OrtSession.SessionOptions().apply { setIntraOpNumThreads(1) }
    private val mel: OrtSession
    private val emb: OrtSession
    private val wake: OrtSession
    private val melIn: String
    private val embIn: String
    private val wakeIn: String
    /** How many embeddings the model wants (16 for about 1.3 s of speech). */
    val span: Int

    private val raw = FloatArray(FRAME + MEL_CONTEXT)
    // Mel frames start as ones, as openWakeWord does, so the first windows are full.
    private val mels = ArrayDeque<FloatArray>().apply { repeat(MEL_WINDOW) { add(FloatArray(32) { 1f }) } }
    private val feats = ArrayDeque<FloatArray>()

    init {
        fun load(name: String) = env.createSession(context.assets.open("${WakeWord.DIR}/$name").use { it.readBytes() }, opts)
        mel = load("melspectrogram.onnx")
        emb = load("embedding_model.onnx")
        wake = load("hey_claude.onnx")
        melIn = mel.inputNames.first()
        embIn = emb.inputNames.first()
        wakeIn = wake.inputNames.first()
        span = ((wake.inputInfo[wakeIn]?.info as? TensorInfo)?.shape?.getOrNull(1) ?: 0L)
            .toInt().takeIf { it in 4..64 } ?: EMBEDDINGS
    }

    /** Starts over, as if listening had just begun. */
    fun reset() {
        raw.fill(0f)
        mels.clear(); repeat(MEL_WINDOW) { mels.add(FloatArray(32) { 1f }) }
        feats.clear()
    }

    fun push(pcm: ShortArray): FloatArray? {
        // Slide the raw buffer: keep the last 480 samples of context, add the new 1280.
        System.arraycopy(raw, FRAME, raw, 0, MEL_CONTEXT)
        for (i in 0 until FRAME) raw[MEL_CONTEXT + i] = pcm[i].toFloat()

        OnnxTensor.createTensor(env, FloatBuffer.wrap(raw), longArrayOf(1, raw.size.toLong())).use { t ->
            mel.run(mapOf(melIn to t)).use { r ->
                val out = flatten(r.get(0).value)
                // Output is [1, 1, frames, 32].
                for (f in 0 until out.size / 32) mels.addLast(FloatArray(32) { out[f * 32 + it] / 10f + 2f })
            }
        }
        while (mels.size > MEL_WINDOW) mels.removeFirst()

        val window = FloatArray(MEL_WINDOW * 32)
        mels.forEachIndexed { i, row -> System.arraycopy(row, 0, window, i * 32, 32) }
        OnnxTensor.createTensor(env, FloatBuffer.wrap(window), longArrayOf(1, MEL_WINDOW.toLong(), 32, 1)).use { t ->
            emb.run(mapOf(embIn to t)).use { r -> feats.addLast(flatten(r.get(0).value).copyOf(96)) }
        }
        while (feats.size > span) feats.removeFirst()
        if (feats.size < span) return null

        val x = FloatArray(span * 96)
        feats.forEachIndexed { i, f -> System.arraycopy(f, 0, x, i * 96, 96) }
        return x
    }

    fun score(x: FloatArray): Float =
        OnnxTensor.createTensor(env, FloatBuffer.wrap(x), longArrayOf(1, span.toLong(), 96)).use { t ->
            wake.run(mapOf(wakeIn to t)).use { r -> flatten(r.get(0).value).firstOrNull() ?: 0f }
        }

    override fun close() {
        runCatching { wake.close() }; runCatching { emb.close() }; runCatching { mel.close() }
        runCatching { opts.close() }
    }

    /** ONNX Runtime returns nested float arrays; this flattens any depth. */
    private fun flatten(v: Any?): FloatArray {
        val out = ArrayList<Float>()
        fun walk(o: Any?) {
            when (o) {
                is FloatArray -> o.forEach { out.add(it) }
                is Array<*> -> o.forEach { walk(it) }
                is Float -> out.add(o)
            }
        }
        walk(v)
        return out.toFloatArray()
    }
}
