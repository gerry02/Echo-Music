package echo.music.iad1tya.playback.crossfade

import echo.music.iad1tya.playback.audio.SongStructure.Kind
import echo.music.iad1tya.playback.audio.SongStructure.Section
import echo.music.iad1tya.playback.crossfade.AutomixPlanner.Length
import echo.music.iad1tya.playback.crossfade.AutomixPlanner.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Short / Medium / Long in the automatic mix, and the slow filter of a long club blend. */
class BlendLengthTest {
  // A club track at 120 bpm (500 ms beats) with a long outro: room for 64 beats.
  private val sections =
    listOf(
      Section(0, 16_250, Kind.INTRO, 40),
      Section(16_250, 48_250, Kind.DROP, 95),
      Section(48_250, 112_250, Kind.BODY, 85),
      Section(112_250, 144_250, Kind.DROP, 95),
      Section(144_250, 240_250, Kind.OUTRO, 50),
    )

  private fun track(durationMs: Long = 260_000) =
    Track(
      bpm = 120f,
      confidence = 0.95f,
      firstBeatOffsetMs = 250,
      durationMs = durationMs,
      downbeatOffsetMs = 250,
      headAnchorMs = 250,
      tailAnchorMs = 250,
      mixInMs = 16_250,
      mixOutMs = 144_250,
      firstSoundMs = 0,
      lastSoundMs = 250_000,
      sections = sections,
    )

  private fun plan(length: Length) =
    AutomixPlanner.plan(track(), track(), positionMs = 60_000, fadeMs = 8_000, tailRoomMs = 7_000, length = length)!!

  @Test
  fun longerPresetsNeverGiveShorterClubBlends() {
    val short = plan(Length.SHORT)
    val medium = plan(Length.MEDIUM)
    val long = plan(Length.LONG)
    assertTrue(medium.reason, medium.club)
    assertTrue("${short.overlapMs} ${medium.overlapMs}", short.overlapMs <= medium.overlapMs)
    assertTrue("${medium.overlapMs} ${long.overlapMs}", medium.overlapMs <= long.overlapMs)
    assertTrue("${short.overlapMs}", short.overlapMs <= 16 * 500L)
    assertTrue("${long.overlapMs}", long.overlapMs <= 64 * 500L)
  }

  @Test
  fun theSlowFilterStartsOpenAndLeavesTheNextSongCleanAfterTheSwap() {
    try {
      for (v in 1..3) {
        AutomixPlanner.clubSweep = v
        val p = plan(Length.LONG)
        assertEquals(v, p.sweep)
        assertEquals(0f, AutomixPlanner.mixAt(p, 0f).outLowPass, 1e-4f)
        for (i in 0..100) {
          val m = AutomixPlanner.mixAt(p, i / 100f)
          assertTrue("v$v at $i: ${m.outLowPass}", m.outLowPass in 0f..0.45f)
          if (i / 100f >= p.bassSwapAt) assertEquals("v$v at $i", 0f, m.inHighPass, 1e-4f)
        }
      }
      // Off by default: no filter at all.
      AutomixPlanner.clubSweep = 0
      val off = plan(Length.LONG)
      assertEquals(0, off.sweep)
      for (i in 0..100) assertEquals(0f, AutomixPlanner.mixAt(off, i / 100f).outLowPass, 0f)
    } finally {
      AutomixPlanner.clubSweep = 0
    }
  }
}
