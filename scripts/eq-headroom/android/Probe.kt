// Regression probe for the equalizer headroom (ClickUp 124ckhdh3z0), Android side: the same checks
// as ios/main.swift, run on the JVM against the real EqualizerAudioProcessor.kt (media3-common).
// Built by scripts/test-eq-headroom.sh.
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import com.lovegaoshi.kotlinaudio.processors.EqualizerAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*
import kotlin.system.exitProcess

const val SR = 44100.0
var failures = 0
fun db(v: Double) = 20 * log10(max(v, 1e-12))

@UnstableApi
fun render(setup: (EqualizerAudioProcessor) -> Unit, events: List<Pair<Double, (EqualizerAudioProcessor) -> Unit>>,
           block: Int, seconds: Int, signal: (Int) -> Double): FloatArray {
    val p = EqualizerAudioProcessor()
    setup(p)
    p.configure(AudioProcessor.AudioFormat(44100, 2, C.ENCODING_PCM_FLOAT))
    p.flush()
    val total = (SR * seconds).toInt()
    val out = FloatArray(total)
    var i = 0; var o = 0
    val pending = events.toMutableList()
    while (i < total) {
        while (pending.isNotEmpty() && i / SR >= pending[0].first) { pending[0].second(p); pending.removeAt(0) }
        val n = min(block, total - i)
        val bb = ByteBuffer.allocateDirect(n * 8).order(ByteOrder.nativeOrder())
        for (k in 0 until n) { val v = signal(i + k).toFloat(); bb.putFloat(v); bb.putFloat(v) }
        bb.flip()
        p.queueInput(bb)
        val res = p.output
        while (res.remaining() >= 8 && o < total) { out[o++] = res.float; res.float }
        i += n
    }
    return out
}

fun amp(x: FloatArray, start: Int, len: Int, f: Double): Double {
    val w = 2 * PI * f / SR; val c = 2 * cos(w); var s1 = 0.0; var s2 = 0.0
    for (i in start until start + len) { val s0 = x[i] + c * s1 - s2; s2 = s1; s1 = s0 }
    val re = s1 - s2 * cos(w); val im = s2 * sin(w)
    return 2 * sqrt(re * re + im * im) / len
}

@UnstableApi
fun pumping(bass: Double, vocal: Double, setup: (EqualizerAudioProcessor) -> Unit): Double {
    val sec = SR.toInt(); val fade = (SR * 0.02).toInt()
    val out = render(setup, emptyList(), 1024, 8) { i ->
        val t = i / SR; val pos = i % (sec * 2)
        var g = 0.0
        if (pos >= sec) { val k = pos - sec; val e = min(k, sec - 1 - k); g = if (e >= fade) 1.0 else 0.5 - 0.5 * cos(PI * e / fade) }
        val v = 0.5 * sin(2 * PI * 220 * t) + 0.3 * sin(2 * PI * 440 * t) + 0.15 * sin(2 * PI * 660 * t) + 0.05 * sin(2 * PI * 880 * t)
        bass * sin(2 * PI * 60 * t) + vocal * g * v
    }
    var on = 0.0; var off = 0.0
    for (s in 2 until 8) {
        val a = amp(out, s * sec + (SR * 0.3).toInt(), (SR * 0.4).toInt(), 60.0)
        if (s % 2 == 1) on += a / 3 else off += a / 3
    }
    return db(off) - db(on)
}

@UnstableApi
fun steady60(p: EqualizerAudioProcessor, rate: Int): Double {
    p.configure(AudioProcessor.AudioFormat(rate, 2, C.ENCODING_PCM_FLOAT))
    p.flush()
    val total = rate * 2
    val out = FloatArray(total)
    var i = 0; var o = 0
    while (i < total) {
        val n = min(1024, total - i)
        val bb = ByteBuffer.allocateDirect(n * 8).order(ByteOrder.nativeOrder())
        for (k in 0 until n) { val v = (0.5 * sin(2 * PI * 60 * (i + k) / rate)).toFloat(); bb.putFloat(v); bb.putFloat(v) }
        bb.flip()
        p.queueInput(bb)
        val res = p.output
        while (res.remaining() >= 8 && o < total) { out[o++] = res.float; res.float }
        i += n
    }
    val len = rate / 2; val start = o - len; val w = 2 * PI * 60 / rate; val c = 2 * cos(w)
    var s1 = 0.0; var s2 = 0.0
    for (j in start until o) { val s0 = out[j] + c * s1 - s2; s2 = s1; s1 = s0 }
    val re = s1 - s2 * cos(w); val im = s2 * sin(w)
    return 2 * sqrt(re * re + im * im) / len
}

@UnstableApi
fun main() {
    for ((label, bass, vocal) in listOf(Triple("mix peaking -2.5 dBFS", 0.40, 0.35), Triple("hot mix peaking -0.4 dBFS", 0.50, 0.45))) {
        val flat = pumping(bass, vocal) { }
        val cases = listOf<Pair<String, (EqualizerAudioProcessor) -> Unit>>(
            "EQ 60 Hz +2 dB" to { it.isEnabled = true; it.setGain(0, 2f) },
            "EQ 60 Hz +3 dB" to { it.isEnabled = true; it.setGain(0, 3f) },
            "EQ bass preset [6,5,3,1,0..]" to { it.isEnabled = true; it.setAllGains(listOf(6f, 5f, 3f, 1f, 0f, 0f, 0f, 0f)) },
            "bass boost, level 0.5" to { it.isBassBoostEnabled = true; it.updateBassBoostLevel(0.5f) },
            "bass boost, level 1" to { it.isBassBoostEnabled = true; it.updateBassBoostLevel(1f) },
            "loudness, level 0.5" to { it.isLoudnessEnabled = true; it.updateLoudnessLevel(0.5f) },
        )
        for ((name, setup) in cases) {
            val p = pumping(bass, vocal, setup)
            val ok = p <= max(flat, 0.0) + 0.05
            if (!ok) failures++
            println(String.format("%s pumping %-50s %5.2f dB (EQ off: %5.2f dB)", if (ok) "PASS" else "FAIL", "$label, $name:", p, flat))
        }
    }
    val own = 0.25 * (2 * PI * 1000 / SR).pow(2) + 0.35 * (2 * PI * 60 / SR).pow(2)
    val switches = listOf<Triple<String, (EqualizerAudioProcessor) -> Unit, List<Pair<Double, (EqualizerAudioProcessor) -> Unit>>>>(
        Triple("bass boost on/off/on", { it.updateBassBoostLevel(0.5f) },
            listOf(1.0 to { p -> p.isBassBoostEnabled = true }, 2.0 to { p -> p.isBassBoostEnabled = false }, 3.0 to { p -> p.isBassBoostEnabled = true })),
        Triple("EQ 60 Hz 0/+6/+2/+12 dB", { it.isEnabled = true; it.setGain(4, -1f) },
            listOf(1.0 to { p -> p.setGain(0, 6f) }, 2.0 to { p -> p.setGain(0, 2f) }, 3.0 to { p -> p.setGain(0, 12f) })),
        Triple("loudness on/level/off", { it.updateLoudnessLevel(0.2f) },
            listOf(1.0 to { p -> p.isLoudnessEnabled = true }, 2.0 to { p -> p.updateLoudnessLevel(0.9f) }, 3.0 to { p -> p.isLoudnessEnabled = false })),
    )
    for (block in listOf(64, 1024, 4096)) {
        for ((name, setup, events) in switches) {
            val out = render(setup, events, block, 4) { i -> val t = i / SR; 0.35 * sin(2 * PI * 60 * t) + 0.25 * sin(2 * PI * 1000 * t) }
            var worst = 0.0
            for (e in events) {
                val s = (e.first * SR).toInt()
                for (j in s until s + (SR * 0.1).toInt()) worst = max(worst, abs(out[j] - 2.0 * out[j - 1] + out[j - 2]))
            }
            val overMs = out.count { abs(it) > 0.794f } * 1000.0 / SR
            val ok = worst <= own * 1.05 && overMs == 0.0
            if (!ok) failures++
            println(String.format("%s switching %-30s block %4d: largest 2nd difference %.5f (signal's own %.5f), above the limiter ceiling %.1f ms",
                if (ok) "PASS" else "FAIL", name, block, worst, own, overMs))
        }
    }
    // Re-prepare: one processor configured again (the next item, a new format) after its gains and the
    // sample rate changed in between. Its headroom must follow, as on a fresh processor.
    val reused = EqualizerAudioProcessor().apply { isEnabled = true; setGain(0, 2f) }
    steady60(reused, 44100)
    reused.setGain(0, 12f)
    val reusedLevel = steady60(reused, 48000)
    val freshLevel = steady60(EqualizerAudioProcessor().apply { isEnabled = true; setGain(0, 12f) }, 48000)
    val reprepareOK = abs(db(reusedLevel) - db(freshLevel)) <= 0.1
    if (!reprepareOK) failures++
    println(String.format("%s re-prepare 60 Hz +2 dB at 44.1 kHz, then +12 dB at 48 kHz: %.2f dBFS (fresh processor: %.2f dBFS)",
        if (reprepareOK) "PASS" else "FAIL", db(reusedLevel), db(freshLevel)))

    println(if (failures == 0) "Android equalizer headroom: all checks passed" else "Android equalizer headroom: $failures check(s) failed")
    exitProcess(if (failures == 0) 0 else 1)
}
