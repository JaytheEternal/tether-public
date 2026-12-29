package com.jaytheeternal.tether

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * "Learn my voice": a personal check on top of Hey Claude, as openWakeWord's custom verifier does it.
 * The owner records themselves saying "Hey Claude" and some ordinary talk; Tether turns each recording into the
 * same features the wake model reads and fits a small logistic regression that tells his "Hey Claude"
 * from everything else. With the check on, the wake model listens more closely (lower threshold) and
 * the check turns away other voices and near misses.
 *
 * Everything stays on the phone, in the app's private files: the recordings and the check.
 */
object Voice {
    const val CLIPS = 20
    const val CLIP_MS = 3_000
    const val TALK_MS = 45_000
    /** How far the wake threshold drops while the check is on. */
    const val LOWER_BY = 0.15f
    private const val RATE = 16_000
    private const val FRAME = 1280

    /** True while the recorder screen is open, so Hey Claude lets go of the mic. */
    @Volatile var recorderOpen = false

    fun dir(context: Context) = File(context.filesDir, "voice").apply { mkdirs() }
    fun clip(context: Context, i: Int) = File(dir(context), "hey_%02d.pcm".format(i))
    fun talk(context: Context) = File(dir(context), "talk.pcm")
    private fun model(context: Context) = File(dir(context), "check.bin")

    fun clipsDone(context: Context) = (0 until CLIPS).count { clip(context, it).length() > 0 }
    fun hasCheck(context: Context) = model(context).length() > 0
    fun checkTrainedAt(context: Context) = model(context).lastModified()
    fun deleteAll(context: Context) { dir(context).listFiles()?.forEach { it.delete() } }

    /** Changes whenever the check is turned on or off or retrained, so listening restarts with it. */
    fun signature(context: Context) = "${Prefs(context).voiceCheck}|${model(context).lastModified()}"

    // ---- recording ----

    /** Records [ms] of audio the way Hey Claude hears it. Blocks; run off the main thread. [level] gets 0..1 loudness. */
    @SuppressLint("MissingPermission")
    fun record(ms: Int, stop: () -> Boolean = { false }, level: (Float) -> Unit = {}): ShortArray {
        val total = RATE * ms / 1000
        val out = ShortArray(total)
        val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, FRAME * 4))
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); throw IllegalStateException("the microphone isn't available") }
        var got = 0
        try {
            rec.startRecording()
            while (got < total && !stop()) {
                val n = rec.read(out, got, minOf(FRAME, total - got))
                if (n <= 0) break
                var peak = 0
                for (i in got until got + n) peak = maxOf(peak, kotlin.math.abs(out[i].toInt()))
                level(peak / 32768f)
                got += n
            }
        } finally {
            runCatching { rec.stop() }
            rec.release()
        }
        return out.copyOf(got)
    }

    fun save(file: File, pcm: ShortArray) {
        val b = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        pcm.forEach { b.putShort(it) }
        file.writeBytes(b.array())
    }

    private fun load(file: File): ShortArray {
        val b = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        return ShortArray(b.remaining() / 2) { b.short }
    }

    /** Wake model score at its best moment in a recording, for "heard it" feedback while recording. */
    fun bestScore(context: Context, pcm: ShortArray): Float = WakeFeatures(context).use { f ->
        windows(f, pcm).maxOfOrNull { it.second } ?: 0f
    }

    /** Runs a recording through the wake pipeline from a fresh start: every window, with its wake score. */
    private fun windows(f: WakeFeatures, pcm: ShortArray): List<Pair<FloatArray, Float>> {
        f.reset()
        val out = ArrayList<Pair<FloatArray, Float>>()
        val frame = ShortArray(FRAME)
        var i = 0
        while (i + FRAME <= pcm.size) {
            System.arraycopy(pcm, i, frame, 0, FRAME)
            f.push(frame)?.let { x -> out.add(x to f.score(x)) }
            i += FRAME
        }
        return out
    }

    // ---- the check ----

    class Verifier(private val mean: FloatArray, private val scale: FloatArray, private val w: FloatArray, private val b: Float, val cutoff: Float) {
        fun prob(x: FloatArray): Float {
            var z = b
            for (i in w.indices) z += w[i] * (x[i] - mean[i]) * scale[i]
            return (1.0 / (1.0 + exp(-z.toDouble()))).toFloat()
        }

        fun write(file: File) = DataOutputStream(file.outputStream().buffered()).use { o ->
            o.writeInt(w.size); o.writeFloat(b); o.writeFloat(cutoff)
            for (a in listOf(mean, scale, w)) a.forEach { o.writeFloat(it) }
        }

        companion object {
            fun read(file: File): Verifier = DataInputStream(file.inputStream().buffered()).use { s ->
                val n = s.readInt(); val b = s.readFloat(); val cutoff = s.readFloat()
                fun arr() = FloatArray(n) { s.readFloat() }
                val mean = arr(); val scale = arr(); val w = arr()
                Verifier(mean, scale, w, b, cutoff)
            }
        }
    }

    fun loadVerifier(context: Context): Verifier? = runCatching { Verifier.read(model(context)) }.getOrNull()

    data class Result(
        val clipsUsed: Int,
        /** Of the clips it was tested on without having seen them, how many it accepted. */
        val heldOutAccepted: Int,
        val heldOutClips: Int,
        /** Of the ordinary talk it was tested on without having seen it, the share it turned away. */
        val talkRejected: Float,
        val cutoff: Float,
    )

    /**
     * Learns the check from the recordings. Positives: the three best windows of each "Hey Claude" clip.
     * Negatives: every other window of the talk recording. Tested five ways, each time leaving a fifth of
     * the clips and the talk out, and the cutoff is set so it still accepts at least 9 in 10 of those.
     */
    fun train(context: Context, progress: (String) -> Unit): Result {
        val pos = ArrayList<Pair<Int, FloatArray>>() // clip index -> window
        val neg = ArrayList<Pair<Int, FloatArray>>() // fold -> window
        var used = 0
        WakeFeatures(context).use { f ->
            for (c in 0 until CLIPS) {
                val file = clip(context, c)
                if (file.length() == 0L) continue
                progress("Reading clip ${c + 1} of $CLIPS")
                val w = windows(f, load(file))
                val best = w.withIndex().maxByOrNull { it.value.second } ?: continue
                if (best.value.second < 0.02f) continue // nothing like "Hey Claude" in it
                used++
                for (j in best.index - 1..best.index + 1) {
                    val win = w.getOrNull(j) ?: continue
                    if (j == best.index || win.second >= best.value.second * 0.5f) pos.add(c to win.first)
                }
            }
            if (talk(context).length() > 0) {
                progress("Reading your talk recording")
                val w = windows(f, load(talk(context)))
                w.forEachIndexed { j, win -> if (j % 2 == 0) neg.add((j * 5 / w.size.coerceAtLeast(1)) to win.first) }
            }
        }
        if (used < 8) throw IllegalStateException("only $used of the clips had \"Hey Claude\" in them; record at least 8")
        if (neg.size < 40) throw IllegalStateException("the talk recording is too short; record at least 15 seconds")

        // Five folds: hold out every fifth clip and a fifth of the talk, train on the rest, test on what was held out.
        val heldScores = ArrayList<Pair<Int, Float>>() // clip -> best prob
        val negScores = ArrayList<Float>()
        for (fold in 0 until 5) {
            progress("Testing it, round ${fold + 1} of 5")
            val tp = pos.filter { it.first % 5 != fold }.map { it.second }
            val tn = neg.filter { it.first != fold }.map { it.second }
            if (tp.isEmpty() || tn.isEmpty()) continue
            val v = fit(tp, tn, 0.5f)
            pos.filter { it.first % 5 == fold }.groupBy { it.first }.forEach { (c, ws) -> heldScores.add(c to ws.maxOf { v.prob(it.second) }) }
            neg.filter { it.first == fold }.forEach { negScores.add(v.prob(it.second)) }
        }
        // The highest cutoff that still accepts at least 9 in 10 held-out clips, kept between 0.1 and 0.5.
        val sorted = heldScores.map { it.second }.sorted()
        val atNinety = sorted.getOrNull((sorted.size * 0.1).toInt()) ?: 0.5f
        val cutoff = (atNinety - 0.02f).coerceIn(0.1f, 0.5f)

        progress("Learning from all your recordings")
        val final = fit(pos.map { it.second }, neg.map { it.second }, cutoff)
        final.write(model(context))
        return Result(
            clipsUsed = used,
            heldOutAccepted = heldScores.count { it.second >= cutoff },
            heldOutClips = heldScores.size,
            talkRejected = if (negScores.isEmpty()) 0f else negScores.count { it < cutoff }.toFloat() / negScores.size,
            cutoff = cutoff,
        )
    }

    /** Logistic regression with L2, both classes weighted equally, on standardised features. */
    private fun fit(pos: List<FloatArray>, neg: List<FloatArray>, cutoff: Float): Verifier {
        val all = pos + neg
        val d = all.first().size
        val mean = FloatArray(d)
        val scale = FloatArray(d)
        for (x in all) for (i in 0 until d) mean[i] += x[i]
        for (i in 0 until d) mean[i] /= all.size
        for (x in all) for (i in 0 until d) { val v = x[i] - mean[i]; scale[i] += v * v }
        for (i in 0 until d) scale[i] = 1f / (sqrt(scale[i] / all.size) + 1e-3f)

        val xs = all.map { x -> FloatArray(d) { (x[it] - mean[it]) * scale[it] } }
        val ys = FloatArray(all.size) { if (it < pos.size) 1f else 0f }
        val cw = FloatArray(all.size) { if (it < pos.size) 0.5f / pos.size else 0.5f / neg.size }
        val l2 = 0.01f
        // Step size from the curvature (largest eigenvalue of the weighted X'X, by power iteration), so it can't overshoot.
        var v = FloatArray(d) { if (it % 2 == 0) 1f else -0.5f }
        var lam = 1f
        repeat(25) {
            val nv = FloatArray(d)
            for (k in xs.indices) {
                val x = xs[k]
                var dot = 0f
                for (i in 0 until d) dot += x[i] * v[i]
                dot *= cw[k]
                for (i in 0 until d) nv[i] += dot * x[i]
            }
            lam = sqrt(nv.fold(0f) { a, e -> a + e * e }).coerceAtLeast(1e-6f)
            v = FloatArray(d) { nv[it] / lam }
        }
        val lr = 1f / (lam / 4f + l2)

        val w = FloatArray(d)
        var b = 0f
        val g = FloatArray(d)
        repeat(400) {
            g.fill(0f)
            var gb = 0f
            for (k in xs.indices) {
                val x = xs[k]
                var z = b
                for (i in 0 until d) z += w[i] * x[i]
                val p = (1.0 / (1.0 + exp(-z.toDouble()))).toFloat()
                val e = (p - ys[k]) * cw[k]
                for (i in 0 until d) g[i] += e * x[i]
                gb += e
            }
            for (i in 0 until d) w[i] -= lr * (g[i] + l2 * w[i])
            b -= lr * gb
        }
        return Verifier(mean, scale, w, b, cutoff)
    }
}
