package echo.music.iad1tya.playback.mix

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** The bench's Signalsmith stretcher keeps WSOLA's time map: output k is input start + k x speed. */
class SignalsmithStretchTest {
  private val dll = "C:/Users/Nicola Gerosa/Desktop/echomusic/build-env/signalsmith-bench/signalsmith_bench.dll"

  @Test
  fun clicksComeOutWhereTheTempoPutsThem() {
    assumeTrue("no bench DLL", File(dll).exists())
    SignalsmithNative.load(dll)
    val rate = 48_000
    val seconds = 20
    // A click every 500 ms (a 120 bpm kick), stereo.
    val x = FloatArray(seconds * rate * 2)
    for (k in 0 until seconds * 2) for (i in 0 until 48) {
      val v = (1f - i / 48f) * 0.8f
      x[(k * rate / 2 + i) * 2] = v
      x[(k * rate / 2 + i) * 2 + 1] = v
    }
    for (speed in listOf(0.95, 1.04)) {
      val start = 2 * rate
      val s = SignalsmithStretch(2, rate, start.toLong()).also { it.speed = speed }
      val out = ArrayList<Float>()
      var fed = start
      while (fed < (seconds - 3) * rate) {
        val y = s.process(x, fed * 2, 512)
        fed += 512
        for (i in 0 until y.size / 2) out += y[i * 2]
      }
      // Each click's onset in the output against where the tempo puts it.
      val errs = ArrayList<Double>()
      for (k in 6 until 24) {
        val inFrame = k * rate / 2
        val expected = (inFrame - start) / speed
        val from = (expected - rate * 0.06).toInt().coerceAtLeast(0)
        val to = (expected + rate * 0.06).toInt().coerceAtMost(out.size - 1)
        if (to <= from) continue
        val peak = (from..to).maxByOrNull { kotlin.math.abs(out[it]) }!!
        errs += (peak - expected) * 1000.0 / rate
      }
      val worst = errs.maxOf { kotlin.math.abs(it) }
      println("speed $speed: click offsets ms ${errs.joinToString { "%.1f".format(it) }}")
      assertTrue("speed $speed: worst %.1f ms".format(worst), worst < 5.0)
    }
  }
}
