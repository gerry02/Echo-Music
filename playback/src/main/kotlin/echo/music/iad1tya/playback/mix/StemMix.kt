package echo.music.iad1tya.playback.mix

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A song's transition window split into stems (vocals, drums, bass, other), at the mixer's rate,
 * from song frame [startFrame]. The four sum to the song.
 */
class StemWindow(val startFrame: Long, val vocals: Array<FloatArray>, val drums: Array<FloatArray>, val bass: Array<FloatArray>, val other: Array<FloatArray>) {
  val frames: Int
    get() = vocals[0].size

  val endFrame: Long
    get() = startFrame + frames

  fun covers(f: Long) = f >= startFrame && f < endFrame

  /** The song itself (the stems summed) at [f], channel [c]. */
  fun mix(f: Long, c: Int): Float {
    val i = (f - startFrame).toInt()
    return vocals[c][i] + drums[c][i] + bass[c][i] + other[c][i]
  }
}

/**
 * The stem mix of a transition, after automix-engine (VertexSelection, LGPL-2.1: its stem curves
 * and numbers, reimplemented): bars of the blend 0..[bars], the cue where the next song takes over.
 *
 * The next song: its other parts from bar 0.35 (high-passed at 320 Hz until shortly before the
 * cue), its drums from 0.75 (high-passed at 170 Hz until the cue), its bass over the bar before the
 * cue; its vocals silent until its first line after the blend. The outgoing song: its other parts
 * start to go at bar 2 (and are dulled at 3.6 kHz in the second half), drums and bass from before
 * the cue, its vocals fade half a bar after its last line; none of it below a floor, which then
 * fades while the next song settles.
 */
class StemCurves(val bars: Float, val cueBar: Float, val outLastLineBar: Float?, val floor: Float) {
  private val k = bars / 8f
  private val tail = minOf(7.5f * k, cueBar + 0.45f * k)

  private fun x(b: Float, s: Float, e: Float): Float {
    val t = if (e <= s) (if (b >= e) 1f else 0f) else ((b - s) / (e - s)).coerceIn(0f, 1f)
    return t * t * (3 - 2 * t)
  }

  private fun fi(b: Float, s: Float, e: Float) = sin(PI / 2 * x(b, s, e)).toFloat()

  private fun fo(b: Float, s: Float, e: Float) = cos(PI / 2 * x(b, s, e)).toFloat()

  private fun floored(g: Float) = floor + (1 - floor) * g

  /** Outgoing stem gains at bar [b] (past the blend: the floor, faded by [fillLeft] 1..0). */
  fun outgoing(b: Float, fillLeft: Float, dst: FloatArray) {
    if (b >= bars) {
      val g = floor * fillLeft
      dst[0] = g; dst[1] = g; dst[2] = 0f; dst[3] = g; dst[4] = 0f
      return
    }
    val vStart = minOf(bars, outLastLineBar ?: cueBar)
    dst[VOCALS] = floored(fo(b, vStart, minOf(bars, vStart + 0.5f * k)))
    dst[DRUMS] = floored(0.68f * fo(b, tail, bars) + 0.32f * fo(b, maxOf(3f * k, cueBar - 2.5f * k), tail))
    // One bassline at a time: the outgoing one goes over the bar before the cue, no floor.
    dst[BASS] = fo(b, maxOf(2f * k, cueBar - 1f * k), minOf(7.7f * k, cueBar + 0.15f * k))
    dst[OTHER] = floored(0.72f * fo(b, tail, bars) + 0.28f * fo(b, 2f * k, tail))
    dst[DARK] = OUT_DARK_SWEEP * fi(b, 4f * k, 6.5f * k) * fo(b, 7f * k, bars)
  }

  /** Incoming stem gains at bar [b] (vocals apart: see [StemMixSource]); [dst][4], [5]: high-pass amounts. */
  fun incoming(b: Float, dst: FloatArray) {
    val bedEnd = minOf(7.5f * k, cueBar + 0.25f * k)
    val rhythmEnd = minOf(7.7f * k, cueBar + 0.15f * k)
    dst[VOCALS] = 0f
    dst[DRUMS] = fi(b, 0.75f * k, rhythmEnd)
    dst[BASS] = fi(b, maxOf(2f * k, cueBar - 1f * k), rhythmEnd)
    dst[OTHER] = fi(b, 0.35f * k, bedEnd)
    // High-pass sweeps (cutoff, not wet/dry): about 250 Hz on its other parts, 120 Hz on its drums,
    // down to nothing a bar before the cue.
    val open = maxOf(1.5f * k, cueBar - 1f * k)
    dst[4] = IN_OTHER_SWEEP * (1f - fi(b, 1f * k, open))
    dst[5] = IN_DRUMS_SWEEP * (1f - fi(b, 1.5f * k, open))
  }

  companion object {
    const val VOCALS = 0
    const val DRUMS = 1
    const val BASS = 2
    const val OTHER = 3
    const val DARK = 4
    /** On [ChannelStrip]'s sweep scales: ~250 Hz, ~120 Hz high-pass; ~6 kHz low-pass. */
    const val IN_OTHER_SWEEP = 0.67f
    const val IN_DRUMS_SWEEP = 0.47f
    const val OUT_DARK_SWEEP = 0.36f
  }
}

/**
 * The next song read from its stems with the transition's gains, before the time stretch: its
 * frames go through the stretcher like the plain decode would. Past the window, the plain decode.
 *
 * [blendStart] is the song frame where the blend starts, [blendFrames] the blend's length in this
 * song's frames (at the blend's stretch). The vocals come in at their first line after the blend
 * ([revealAt], two stages as automix-engine: to about 0.4 before the line, whole just after).
 */
class StemMixSource(
  private val inner: PcmSource,
  private val window: StemWindow,
  private val curves: StemCurves,
  private val blendStart: Long,
  private val blendFrames: Double,
  rate: Int,
  private val channels: Int = 2,
  /** The latest the vocals may come in, in frames after the blend (the next song settling). */
  latestAfterBlend: Long = (6.48 * rate).toLong(),
) : PcmSource {
  private var position = blendStart
  private val gains = FloatArray(6)
  private val otherStrip = ChannelStrip(rate, channels).apply { gain = 0f }
  private val drumsStrip = ChannelStrip(rate, channels).apply { gain = 0f }
  private val otherBuf = FloatArray(SUB * channels)
  private val drumsBuf = FloatArray(SUB * channels)
  private val sumBuf = FloatArray(SUB * channels)
  private val tmp = FloatArray(4096 * channels)
  private val lead = (0.6 * rate).toLong()
  private val tailLen = (0.6 * rate).toLong()

  /** Where the next song's vocals come in (song frame): its first line after the blend. */
  val revealAt: Long =
    minOf(
      findLine(window, (blendStart + blendFrames).toLong(), rate),
      window.endFrame - lead - tailLen,
      (blendStart + blendFrames).toLong() + latestAfterBlend,
    )
  /** By when they are whole. */
  val revealEnd: Long = revealAt + tailLen

  override fun read(dst: FloatArray, maxFrames: Int): Int {
    // Keep the decode in step: its frames are read and dropped where the stems stand for them.
    val n = minOf(maxFrames, tmp.size / channels)
    val got = inner.read(tmp, n)
    if (got <= 0) return got
    var i = 0
    while (i < got) {
      val f = position + i
      if (!window.covers(f)) {
        for (c in 0 until channels) dst[i * channels + c] = tmp[i * channels + c]
        i++
        continue
      }
      val m = minOf(SUB, got - i, (window.endFrame - f).toInt())
      val bar = ((f - blendStart) / blendFrames * curves.bars).toFloat()
      curves.incoming(bar, gains)
      otherStrip.gain = gains[StemCurves.OTHER]
      otherStrip.highPass = gains[4]
      drumsStrip.gain = gains[StemCurves.DRUMS]
      drumsStrip.highPass = gains[5]
      val w0 = (f - window.startFrame).toInt()
      for (j in 0 until m) for (c in 0 until channels) {
        otherBuf[j * channels + c] = window.other[c][w0 + j]
        drumsBuf[j * channels + c] = window.drums[c][w0 + j]
      }
      java.util.Arrays.fill(sumBuf, 0f)
      otherStrip.processAdd(otherBuf, 0, sumBuf, 0, m)
      drumsStrip.processAdd(drumsBuf, 0, sumBuf, 0, m)
      for (j in 0 until m) {
        val v = vocalGain(f + j)
        for (c in 0 until channels) {
          dst[(i + j) * channels + c] =
            sumBuf[j * channels + c] + window.vocals[c][w0 + j] * v + window.bass[c][w0 + j] * gains[StemCurves.BASS]
        }
      }
      i += m
    }
    position += got
    return got
  }

  private fun vocalGain(f: Long): Float {
    if (f < revealAt - lead) return 0f
    if (f < revealAt) return 0.4f * smooth((f - (revealAt - lead)).toFloat() / lead)
    if (f < revealEnd) return 0.4f + 0.6f * smooth((f - revealAt).toFloat() / tailLen)
    return 1f
  }

  private fun smooth(t: Float): Float {
    val x = t.coerceIn(0f, 1f)
    return x * x * (3 - 2 * x)
  }

  companion object {
    /**
     * The first vocal line in [w] from song frame [from]: 50 ms frames of the vocal stem, a
     * threshold 15 dB under its 75th percentile (not under -42 dB), a line being 0.75 s of voice
     * after a pause (automix-engine's rule). None: the window's end.
     */
    fun findLine(w: StemWindow, from: Long, rate: Int): Long {
      val hop = rate / 20
      val n = w.frames / hop
      if (n < 4) return w.endFrame
      val db = FloatArray(n) { k ->
        var s = 0.0
        for (i in k * hop until (k + 1) * hop) {
          val m = (w.vocals[0][i] + w.vocals[1][i]) * 0.5
          s += m * m
        }
        (10 * log10(s / hop + 1e-12)).toFloat()
      }
      val sorted = db.sorted()
      val ref = sorted[(sorted.size * 0.75).toInt().coerceAtMost(sorted.size - 1)]
      val thr = maxOf(-42f, ref - 15f)
      val active = BooleanArray(n) { k ->
        var c = 0
        for (j in maxOf(0, k - 1)..minOf(n - 1, k + 1)) if (db[j] > thr) c++
        c >= 2
      }
      val first = ((from - w.startFrame) / hop).toInt().coerceIn(1, n - 1)
      for (k in first until n) {
        if (active[k] && !active[k - 1]) {
          var len = 0
          while (k + len < n && active[k + len]) len++
          if (len >= 15) return w.startFrame + k.toLong() * hop
        }
      }
      return w.endFrame
    }

    /** RMS of a buffer, for the tests. */
    fun rms(x: FloatArray): Double = sqrt(x.sumOf { it.toDouble() * it } / x.size.coerceAtLeast(1))
  }
}

/**
 * The outgoing song through its stems with the transition's gains, frame by frame, in place of
 * the player's samples (which the stems sum to).
 */
class StemOutgoing(private val window: StemWindow, private val curves: StemCurves, rate: Int, private val channels: Int = 2) {
  private val gains = FloatArray(5)
  private val otherStrip = ChannelStrip(rate, channels).apply { gain = 1f }
  private val otherBuf = FloatArray(SUB * channels)
  private val sumBuf = FloatArray(SUB * channels)

  /**
   * Writes [n] (at most [SUB]) frames from song frame [f], the first at bar [bar] (fill 1..0 past
   * the blend), into [dst] at [at]; frames outside the window are silence.
   */
  fun block(f: Long, n: Int, bar: Float, fillLeft: Float, dst: FloatArray, at: Int) {
    curves.outgoing(bar, fillLeft, gains)
    otherStrip.gain = gains[StemCurves.OTHER]
    otherStrip.lowPass = gains[StemCurves.DARK]
    for (j in 0 until n) for (c in 0 until channels) {
      val w = f + j - window.startFrame
      otherBuf[j * channels + c] = if (window.covers(f + j)) window.other[c][w.toInt()] else 0f
    }
    java.util.Arrays.fill(sumBuf, 0f)
    otherStrip.processAdd(otherBuf, 0, sumBuf, 0, n)
    for (j in 0 until n) {
      val inside = window.covers(f + j)
      val w = (f + j - window.startFrame).toInt()
      for (c in 0 until channels) {
        dst[at + j * channels + c] =
          if (!inside) 0f
          else sumBuf[j * channels + c] + window.vocals[c][w] * gains[StemCurves.VOCALS] +
            window.drums[c][w] * gains[StemCurves.DRUMS] + window.bass[c][w] * gains[StemCurves.BASS]
      }
    }
  }
}

/** Frames per step of the stems' gains (the strips ease within it). */
const val SUB = 64
