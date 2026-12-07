package echo.music.iad1tya.playback.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The shape of a whole song, on its bar grid: where the intro ends and the first drop (or first
 * chorus at full power) comes, where breakdowns are, where the outro starts. A DJ mixes at those
 * moments: out of a song at a breakdown or its outro, into the next one so its drop lands as the
 * blend ends.
 *
 * From three loudness curves over the whole song (bass, all, highs; [Features], 100 ms blocks),
 * averaged per bar and per 8-bar phrase; the phrase grid is the one whose boundaries fall on the
 * biggest changes.
 */
object SongStructure {

  enum class Kind(val code: Char) {
    INTRO('I'),
    /** Full power: a drop, a chorus, a verse with the whole beat. */
    BODY('B'),
    /** The first bar of full power after an intro or a breakdown. */
    DROP('D'),
    /** Quieter, thinner (bass gone) in the middle of the song. */
    BREAKDOWN('K'),
    OUTRO('O');

    companion object {
      fun of(c: Char) = entries.firstOrNull { it.code == c }
    }
  }

  data class Section(val startMs: Long, val endMs: Long, val kind: Kind, /** 0..100 */ val energy: Int)

  /** Loudness per 100 ms block of a whole song: bass (< 150 Hz), all, highs (> 4 kHz). */
  class Features(private val sampleRate: Int) {
    private val blockSamples = sampleRate / 10
    private val low = Lp(sampleRate, 150.0)
    private val high = Hp(sampleRate, 4_000.0)
    private var n = 0
    private var sLow = 0.0
    private var sAll = 0.0
    private var sHigh = 0.0
    private val lowB = ArrayList<Float>()
    private val allB = ArrayList<Float>()
    private val highB = ArrayList<Float>()

    fun add(x: FloatArray, from: Int = 0, count: Int = x.size - from) {
      for (i in from until from + count) {
        val v = x[i].toDouble()
        val l = low.run(v)
        val h = high.run(v)
        sLow += l * l
        sAll += v * v
        sHigh += h * h
        if (++n == blockSamples) {
          lowB += sqrt(sLow / n).toFloat()
          allB += sqrt(sAll / n).toFloat()
          highB += sqrt(sHigh / n).toFloat()
          n = 0
          sLow = 0.0
          sAll = 0.0
          sHigh = 0.0
        }
      }
    }

    val blocks: Int
      get() = allB.size

    fun low() = lowB.toFloatArray()

    fun all() = allB.toFloatArray()

    fun high() = highB.toFloatArray()

    private class Lp(rate: Int, hz: Double) {
      private val b = biquad(rate, hz, true)
      private var z1 = 0.0
      private var z2 = 0.0

      fun run(x: Double): Double {
        val y = b[0] * x + z1
        z1 = b[1] * x - b[3] * y + z2
        z2 = b[2] * x - b[4] * y
        return y
      }
    }

    private class Hp(rate: Int, hz: Double) {
      private val b = biquad(rate, hz, false)
      private var z1 = 0.0
      private var z2 = 0.0

      fun run(x: Double): Double {
        val y = b[0] * x + z1
        z1 = b[1] * x - b[3] * y + z2
        z2 = b[2] * x - b[4] * y
        return y
      }
    }

    companion object {
      private fun biquad(rate: Int, hz: Double, lowPass: Boolean): DoubleArray {
        val w = 2 * PI * hz / rate
        val cw = cos(w)
        val alpha = sin(w) / (2 * 0.7071067811865476)
        val a0 = 1 + alpha
        return if (lowPass) {
          doubleArrayOf((1 - cw) / 2 / a0, (1 - cw) / a0, (1 - cw) / 2 / a0, -2 * cw / a0, (1 - alpha) / a0)
        } else {
          doubleArrayOf((1 + cw) / 2 / a0, -(1 + cw) / a0, (1 + cw) / 2 / a0, -2 * cw / a0, (1 - alpha) / a0)
        }
      }
    }
  }

  const val BLOCK_MS = 100.0
  const val PHRASE_BARS = 8

  /**
   * The sections of a song from its [features], on its bar grid ([bpm], a downbeat at
   * [barAnchorMs]). Null when the song is too short or has no beat.
   */
  fun analyze(features: Features, bpm: Float, barAnchorMs: Double, durationMs: Long): List<Section>? =
    analyze(features.low(), features.all(), features.high(), bpm, barAnchorMs, durationMs)

  fun analyze(
    low: FloatArray,
    all: FloatArray,
    high: FloatArray,
    bpm: Float,
    barAnchorMs: Double,
    durationMs: Long,
  ): List<Section>? {
    if (bpm <= 0f || all.size < 300) return null
    val barMs = 4 * 60_000.0 / bpm
    val first = barAnchorMs - floor(barAnchorMs / barMs) * barMs
    val bars = floor((all.size * BLOCK_MS - first) / barMs).toInt()
    if (bars < PHRASE_BARS * 3) return null
    fun perBar(x: FloatArray): DoubleArray =
      DoubleArray(bars) { k ->
        val from = ((first + k * barMs) / BLOCK_MS).toInt()
        val to = ((first + (k + 1) * barMs) / BLOCK_MS).toInt().coerceAtMost(x.size)
        var s = 0.0
        for (i in from until to) s += x[i]
        if (to > from) s / (to - from) else 0.0
      }
    val bLow = normalize(perBar(low))
    val bAll = normalize(perBar(all))
    val bHigh = normalize(perBar(high))
    val intensity = DoubleArray(bars) { 0.45 * bAll[it] + 0.4 * bLow[it] + 0.15 * bHigh[it] }

    // The phrase grid: the offset (in bars) whose boundaries fall on the biggest changes.
    val change = DoubleArray(bars) { k -> if (k == 0) 0.0 else abs(intensity[k] - intensity[k - 1]) + abs(bLow[k] - bLow[k - 1]) }
    val offset =
      (0 until PHRASE_BARS).maxByOrNull { o ->
        var s = 0.0
        var k = o
        while (k < bars) {
          s += change[k]
          k += PHRASE_BARS
        }
        s
      } ?: 0

    // Phrases (the first may be shorter: the bars before the grid's first boundary).
    class Phrase(val from: Int, val to: Int, val power: Double, val bass: Double)
    val phrases = ArrayList<Phrase>()
    var k = 0
    var next = if (offset == 0) PHRASE_BARS else offset
    while (k < bars) {
      val to = minOf(next, bars)
      var p = 0.0
      var b = 0.0
      for (i in k until to) {
        p += intensity[i]
        b += bLow[i]
      }
      phrases += Phrase(k, to, p / (to - k), b / (to - k))
      k = to
      next = to + PHRASE_BARS
    }
    val top = phrases.maxOf { it.power }
    fun full(ph: Phrase) = ph.power >= 0.72 * top && ph.bass >= 0.45

    val firstFull = phrases.indexOfFirst(::full)
    val lastFull = phrases.indexOfLast(::full)
    if (firstFull < 0) return null
    val kinds =
      phrases.mapIndexed { i, ph ->
        when {
          i < firstFull -> Kind.INTRO
          i > lastFull -> Kind.OUTRO
          full(ph) -> if (i == firstFull || !full(phrases[i - 1])) Kind.DROP else Kind.BODY
          else -> Kind.BREAKDOWN
        }
      }
    // Sections: runs of the same kind (a drop is its phrase, then the body goes on).
    fun ms(bar: Int) = (first + bar * barMs).toLong()
    val out = ArrayList<Section>()
    var i = 0
    while (i < phrases.size) {
      var j = i + 1
      if (kinds[i] != Kind.DROP) while (j < phrases.size && kinds[j] == kinds[i]) j++
      var p = 0.0
      var n = 0
      for (q in i until j) {
        p += phrases[q].power * (phrases[q].to - phrases[q].from)
        n += phrases[q].to - phrases[q].from
      }
      val endMs = if (j == phrases.size) durationMs else ms(phrases[j].from)
      out += Section(if (i == 0) 0L else ms(phrases[i].from), endMs, kinds[i], (100 * p / n / top).toInt().coerceIn(0, 100))
      i = j
    }
    // A drop starts on the bar where the bass comes in: the phrase grid can put it a bar or two off
    // (the user heard drops landing late). Within two bars of it, the biggest rise of the bass; or
    // as much as half a phrase before it, where the bass came back whole halfway through the phrase
    // before (a 4-bar break then the drop, one phrase of the grid: read as all breakdown, the drop
    // 16 beats late — a blend then ran over the outgoing drop and swapped after it).
    for (q in 1 until out.size) {
      if (out[q].kind != Kind.DROP) continue
      val k = Math.round((out[q].startMs - first) / barMs).toInt()
      val back = (maxOf(1, k - PHRASE_BARS / 2) until maxOf(1, k - 2)).filter { b ->
        b < bars && (b until minOf(k, bars)).all { bLow[it] >= 0.6 } && bLow[b - 1] < 0.3
      }
      val best =
        back.firstOrNull()
          ?: (maxOf(1, k - 2)..minOf(bars - 1, k + 2)).maxByOrNull { bLow[it] - bLow[it - 1] } ?: continue
      if (best == k) continue
      val at = ms(best)
      if (at <= out[q - 1].startMs || at >= out[q].endMs) continue
      out[q - 1] = out[q - 1].copy(endMs = at)
      out[q] = out[q].copy(startMs = at)
    }
    return out
  }

  /** Bars' values over the song's loud level (its 90th percentile): 1 is full. */
  private fun normalize(x: DoubleArray): DoubleArray {
    val sorted = x.sorted()
    val ref = sorted[(sorted.size * 0.9).toInt().coerceAtMost(sorted.size - 1)].coerceAtLeast(1e-9)
    return DoubleArray(x.size) { (x[it] / ref).coerceAtMost(1.5) }
  }

  /** "I:0:15400:30;D:15400:..." */
  fun encode(sections: List<Section>): String =
    sections.joinToString(";") { "${it.kind.code}:${it.startMs}:${it.endMs}:${it.energy}" }

  fun decode(s: String?): List<Section>? =
    s?.takeIf { it.isNotBlank() }?.split(';')?.mapNotNull { part ->
      val f = part.split(':')
      if (f.size != 4) return@mapNotNull null
      Section(f[1].toLongOrNull() ?: return@mapNotNull null, f[2].toLongOrNull() ?: return@mapNotNull null, Kind.of(f[0].firstOrNull() ?: ' ') ?: return@mapNotNull null, f[3].toIntOrNull() ?: 0)
    }?.takeIf { it.isNotEmpty() }
}
