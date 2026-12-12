package echo.music.iad1tya.playback.mix

import kotlin.math.floor
import kotlin.math.roundToLong

/** Signalsmith Stretch (MIT) through a DLL built for the PC bench (build-env/signalsmith-bench). */
object SignalsmithNative {
  @JvmStatic external fun create(channels: Int, block: Int, interval: Int, split: Boolean): Long
  @JvmStatic external fun destroy(h: Long)
  @JvmStatic external fun inputLatency(h: Long): Int
  @JvmStatic external fun outputLatency(h: Long): Int
  @JvmStatic external fun seek(h: Long, input: FloatArray, offFrames: Int, frames: Int, rate: Double)
  @JvmStatic external fun process(h: Long, input: FloatArray, offFrames: Int, inFrames: Int, output: FloatArray, outFrames: Int)

  private var loaded = false

  fun load(path: String = "C:/Users/Nicola Gerosa/Desktop/echomusic/build-env/signalsmith-bench/signalsmith_bench.dll") {
    if (!loaded) System.load(path)
    loaded = true
  }
}

/** Time spent in a stretcher's process(), for the bench's CPU comparison. */
object StretchClock {
  @Volatile var nanos = 0L
  @Volatile var outFrames = 0L

  fun reset() {
    nanos = 0
    outFrames = 0
  }
}

/** WSOLA as the app has it, timed. */
class TimedStretch(private val inner: Stretch) : Stretch by inner {
  override fun process(input: FloatArray, offset: Int, frames: Int): FloatArray {
    val t = System.nanoTime()
    val y = inner.process(input, offset, frames)
    StretchClock.nanos += System.nanoTime() - t
    StretchClock.outFrames += y.size / 2
    return y
  }
}

/**
 * Signalsmith Stretch fed like [TimeStretcher]: the caller's input in order, from [startFrame]. It
 * looks ahead in the same array by its input latency, primed the way ClubCraft's deck does
 * (pre-roll up to the heard position plus the input latency, the output latency run and dropped),
 * so output frame k is input frame startFrame + k x speed, as WSOLA's are.
 */
class SignalsmithStretch(private val channels: Int, rate: Int, private val startFrame: Long) : Stretch {
  private val h = SignalsmithNative.create(channels, (rate * 0.12).toInt(), (rate * 0.03).toInt(), false)
  private val inLat = SignalsmithNative.inputLatency(h)
  private val outLat = SignalsmithNative.outputLatency(h)
  private val pre = (rate * 0.12).toInt() + (rate * 0.03).toInt()
  private var primed = false
  private var feed = 0L
  private var heard = startFrame.toDouble()
  private var carry = 0.0

  override var speed = 1.0

  override val nominalInputPosition: Double
    get() = heard - carry * speed

  private fun slice(input: FloatArray, from: Long, frames: Int): FloatArray {
    val y = FloatArray(frames * channels)
    val total = input.size / channels
    for (i in 0 until frames) {
      val f = from + i
      if (f < 0 || f >= total) continue
      for (c in 0 until channels) y[i * channels + c] = input[(f * channels + c).toInt()]
    }
    return y
  }

  override fun process(input: FloatArray, offset: Int, frames: Int): FloatArray {
    val t = System.nanoTime()
    val at = (offset / channels).toLong()
    if (!primed) {
      primed = true
      heard = at.toDouble()
      val preEnd = at + inLat
      SignalsmithNative.seek(h, slice(input, preEnd - pre, pre), 0, pre, speed)
      feed = preEnd
      val m = (outLat * speed).roundToLong().toInt()
      SignalsmithNative.process(h, slice(input, feed, m), 0, m, FloatArray(outLat * channels), outLat)
      feed += m
    }
    val heardEnd = (at + frames).toDouble()
    val outExact = (heardEnd - heard) / speed + carry
    val outN = floor(outExact).toInt()
    carry = outExact - outN
    val target = (heardEnd + inLat + outLat * speed).roundToLong()
    val inN = (target - feed).coerceAtLeast(0L).toInt()
    val out = FloatArray(outN * channels)
    if (outN > 0 || inN > 0) SignalsmithNative.process(h, slice(input, feed, inN), 0, inN, out, outN)
    feed += inN
    heard = heardEnd
    StretchClock.nanos += System.nanoTime() - t
    StretchClock.outFrames += outN
    return out
  }
}
