package echo.music.iad1tya.playback.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import echo.music.iad1tya.playback.mix.Resampler
import java.io.Closeable
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The voice of a piece of music, apart from the rest, with Open-Unmix's vocals model (UMX-HQ, MIT;
 * int8 ONNX, shipped in the app): 44.1 kHz stereo, Hann STFT 4096 / hop 1024, the mixture's
 * magnitudes in, the voice's out, 960 frames (22 s) a run. The voice is the mixture under a soft
 * (Wiener) mask; the rest is the mixture less the voice, so the two always sum back to the song.
 *
 * It is what a DJ's stems do: the next song's voice over the outgoing beat, the outgoing voice out
 * when the next one starts singing. And it is a voice detector that hears singing over a beat,
 * which Silero (made for speech) often did not: an EDM vocal read as "0 % voice".
 */
class UmxVocals(model: ByteArray) : VocalDetector, Closeable {
  private val env = OrtEnvironment.getEnvironment()
  private val session = env.createSession(model, OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) })

  /** A piece split: [vocals] and [rest] (stereo interleaved, the input's rate), and the voice's activity. */
  class Split(val vocals: FloatArray, val rest: FloatArray, val activity: FloatArray, val frameMs: Double)

  /**
   * Splits interleaved stereo [pcm] at [rate]. [shouldCancel] is asked between runs. Null when
   * cancelled.
   */
  fun split(pcm: FloatArray, rate: Int, shouldCancel: () -> Boolean = { false }): Split? {
    val frames = pcm.size / 2
    val x = if (rate == RATE) pcm else Resampler(rate, RATE, 2).process(pcm, 0, frames)
    val n = x.size / 2
    val left = FloatArray(n) { x[it * 2] }
    val right = FloatArray(n) { x[it * 2 + 1] }
    val chans = arrayOf(left, right)
    val stftFrames = ceil((PAD + n).toDouble() / HOP).toInt()
    val total = (stftFrames - 1) * HOP + N_FFT
    val voice = Array(2) { FloatArray(total) }
    val wsum = FloatArray(total)
    for (i in 0 until stftFrames) {
      val at = i * HOP
      for (k in 0 until N_FFT) wsum[at + k] += WINDOW[k] * WINDOW[k]
    }
    val activity = FloatArray(stftFrames)
    val re = DoubleArray(N_FFT)
    val im = DoubleArray(N_FFT)
    val bre = DoubleArray(N_FFT)
    val bim = DoubleArray(N_FFT)
    var f0 = 0
    while (f0 < stftFrames) {
      if (shouldCancel()) return null
      val count = minOf(T, stftFrames - f0)
      val specRe = Array(2) { Array(count) { FloatArray(BINS) } }
      val specIm = Array(2) { Array(count) { FloatArray(BINS) } }
      // [1, 2, BINS, T]: channel, bin, frame.
      val mag = FloatArray(2 * BINS * T)
      for (c in 0 until 2) for (j in 0 until count) {
        val start = (f0 + j) * HOP - PAD
        val s = chans[c]
        for (k in 0 until N_FFT) {
          val t = start + k
          re[k] = if (t in 0 until n) s[t] * WINDOW[k].toDouble() else 0.0
          im[k] = 0.0
        }
        fft(re, im)
        for (b in 0 until BINS) {
          specRe[c][j][b] = re[b].toFloat()
          specIm[c][j][b] = im[b].toFloat()
          mag[(c * BINS + b) * T + j] = sqrt(re[b] * re[b] + im[b] * im[b]).toFloat()
        }
      }
      val est =
        OnnxTensor.createTensor(env, FloatBuffer.wrap(mag), longArrayOf(1, 2, BINS.toLong(), T.toLong())).use { t ->
          session.run(mapOf(session.inputNames.first() to t)).use { r ->
            val buf = (r[0] as OnnxTensor).floatBuffer
            FloatArray(buf.remaining()).also { buf.get(it) }
          }
        }
      for (j in 0 until count) {
        // The voice's share of the singing band (200 Hz - 4 kHz) in this frame, both channels.
        var ev = 0.0
        var em = 0.0
        for (c in 0 until 2) for (b in VOICE_LO..VOICE_HI) {
          val m = mag[(c * BINS + b) * T + j].toDouble()
          val v = minOf(est[(c * BINS + b) * T + j].toDouble(), m)
          ev += v * v
          em += m * m
        }
        activity[f0 + j] = if (em < 1e-9) -120f else (10 * log10(ev / em + 1e-12)).toFloat()
        activity[f0 + j] = maxOf(activity[f0 + j], -120f)
        for (c in 0 until 2) {
          for (b in 0 until BINS) {
            val m = mag[(c * BINS + b) * T + j].toDouble()
            val v = minOf(est[(c * BINS + b) * T + j].toDouble(), m)
            val r2 = maxOf(m - v, 0.0)
            val mask = (v * v) / (v * v + r2 * r2 + 1e-10)
            bre[b] = specRe[c][j][b] * mask
            bim[b] = specIm[c][j][b] * mask
          }
          for (b in BINS until N_FFT) {
            bre[b] = bre[N_FFT - b]
            bim[b] = -bim[N_FFT - b]
          }
          for (k in 0 until N_FFT) bim[k] = -bim[k]
          fft(bre, bim)
          val o = voice[c]
          val at = (f0 + j) * HOP
          for (k in 0 until N_FFT) o[at + k] += (bre[k] / N_FFT * WINDOW[k]).toFloat()
        }
      }
      f0 += T
    }
    val v44 = FloatArray(n * 2) { i ->
      val k = i / 2
      val w = wsum[PAD + k]
      if (w > 1e-8f) voice[i % 2][PAD + k] / w else 0f
    }
    val v = if (rate == RATE) v44 else Resampler(RATE, rate, 2).process(v44, 0, n).let { r ->
      // The resampler may give a frame more or less: to the input's length.
      FloatArray(frames * 2) { if (it < r.size) r[it] else 0f }
    }
    val rest = FloatArray(frames * 2) { pcm[it] - v[it] }
    return Split(v, rest, activity, HOP * 1000.0 / RATE)
  }

  /** Where [split]'s voice sings (ms ranges from the piece's start). */
  fun ranges(s: Split): List<LongRange> = segments(s.activity, s.frameMs, -PAD * 1000.0 / RATE)

  override fun vocals(pcm: MonoPcm): List<LongRange> {
    val st = FloatArray(pcm.samples.size * 2) { pcm.samples[it / 2] }
    val s = split(st, pcm.sampleRate) ?: return emptyList()
    return ranges(s)
  }

  override fun close() = session.close()

  companion object {
    const val RATE = 44_100
    private const val N_FFT = 4096
    private const val HOP = 1024
    private const val PAD = N_FFT - HOP
    private const val T = 960
    private const val BINS = N_FFT / 2 + 1
    private val VOICE_LO = 200 * N_FFT / RATE
    private val VOICE_HI = 4_000 * N_FFT / RATE
    /** The voice's share of the singing band, in dB, above which a frame sings. */
    const val SINGING_DB = -9f
    private val WINDOW = FloatArray(N_FFT) { (0.5 - 0.5 * cos(2 * PI * it / N_FFT)).toFloat() }
    private val cosTable = DoubleArray(N_FFT / 2) { cos(2 * PI * it / N_FFT) }
    private val sinTable = DoubleArray(N_FFT / 2) { sin(2 * PI * it / N_FFT) }

    /**
     * Frames over [SINGING_DB] joined into ranges (ms, [offsetMs] for the STFT's padding): gaps
     * under 300 ms bridged, ranges under 500 ms dropped, as the Silero detector does.
     */
    internal fun segments(activity: FloatArray, frameMs: Double, offsetMs: Double): List<LongRange> {
      val out = ArrayList<LongRange>()
      var start = -1
      var lastOn = -1
      fun close() {
        if (start >= 0 && (lastOn - start + 1) * frameMs >= 500) {
          val a = (start * frameMs + offsetMs).coerceAtLeast(0.0).toLong()
          val b = ((lastOn + 1) * frameMs + offsetMs).coerceAtLeast(0.0).toLong()
          if (b > a) out += a..b
        }
        start = -1
      }
      for (k in activity.indices) {
        if (activity[k] > SINGING_DB) {
          if (start < 0) start = k
          lastOn = k
        } else if (start >= 0 && (k - lastOn) * frameMs > 300) {
          close()
        }
      }
      close()
      return out
    }

    private fun fft(re: DoubleArray, im: DoubleArray) {
      val n = re.size
      var j = 0
      for (i in 1 until n) {
        var bit = n shr 1
        while (j and bit != 0) {
          j = j xor bit
          bit = bit shr 1
        }
        j = j xor bit
        if (i < j) {
          var t = re[i]; re[i] = re[j]; re[j] = t
          t = im[i]; im[i] = im[j]; im[j] = t
        }
      }
      var len = 2
      while (len <= n) {
        val half = len / 2
        val step = n / len
        var i = 0
        while (i < n) {
          for (k in 0 until half) {
            val wr = cosTable[k * step]
            val wi = -sinTable[k * step]
            val a = i + k
            val b = a + half
            val xr = re[b] * wr - im[b] * wi
            val xi = re[b] * wi + im[b] * wr
            re[b] = re[a] - xr
            im[b] = im[a] - xi
            re[a] += xr
            im[a] += xi
          }
          i += len
        }
        len = len shl 1
      }
    }
  }
}
