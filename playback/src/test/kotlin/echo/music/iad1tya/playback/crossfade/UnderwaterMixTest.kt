package echo.music.iad1tya.playback.crossfade

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The underwater curves keep YumaPlayer's shape (its StagedCrossfadeCurve and BassSwapCurve tests). */
class UnderwaterMixTest {
  private fun at(p: Float) = AutomixPlanner.underwaterMix(p)

  @Test
  fun theOutgoingSongPlaysAloneAtFullLevelUntilTheNextOneComesIn() {
    for (i in 0..29) {
      val m = at(i / 100f)
      assertEquals(1f, m.outGain, 1e-4f)
      assertEquals(0f, m.inGain, 1e-4f)
    }
    assertEquals(0f, at(1f).outGain, 1e-4f)
    assertEquals(1f, at(1f).inGain, 1e-4f)
  }

  @Test
  fun theTwoLevelsNeverSumOverOne() {
    for (i in 0..1000) {
      val m = at(i / 1000f)
      assertTrue("p=${i / 1000f}", m.outGain + m.inGain <= 1f + 1e-4f)
    }
  }

  @Test
  fun theOutgoingSongDivesUnderTheLowPassAndHoldsBeforeTheLevelsMove() {
    assertEquals(0f, at(0f).outLowPass, 1e-4f)
    val held = at(0.4f).outLowPass
    assertEquals(held, at(0.35f).outLowPass, 1e-4f)
    assertEquals(held, at(0.45f).outLowPass, 1e-4f)
    assertTrue(at(1f).outLowPass > held)
  }

  @Test
  fun theBassesSwapBetween45And55PercentOneAtATime() {
    val full = 24f / 26f
    assertEquals(full, at(0.44f).inBassCut, 1e-4f)
    assertEquals(0f, at(0.44f).outBassCut, 1e-4f)
    assertEquals(0f, at(0.56f).inBassCut, 1e-4f)
    assertEquals(full, at(0.56f).outBassCut, 1e-4f)
    // The middle: the next song's bass at 0.55 of its level, the outgoing one at 0.45.
    val m = at(0.5f)
    assertTrue(m.inBassCut < m.outBassCut)
  }
}
