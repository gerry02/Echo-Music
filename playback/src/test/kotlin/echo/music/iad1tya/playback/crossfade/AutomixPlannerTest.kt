package echo.music.iad1tya.playback.crossfade

import echo.music.iad1tya.playback.crossfade.AutomixPlanner.Style
import echo.music.iad1tya.playback.crossfade.AutomixPlanner.Track
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomixPlannerTest {

  /** 120 BPM: a beat is 500 ms, a bar 2 s; bars start at 250 + k * 2000. */
  private fun track(
    bpm: Float = 120f,
    durationMs: Long = 200_000,
    mixIn: Long? = 8_250,
    mixOut: Long? = 182_250,
    lastSound: Long? = 198_000,
    firstSound: Long? = 0,
    confidence: Float = 0.8f,
    anchor: Long = 250,
    trusted: Boolean = true,
  ) =
    Track(
      bpm = bpm,
      confidence = confidence,
      firstBeatOffsetMs = anchor,
      durationMs = durationMs,
      downbeatOffsetMs = anchor,
      headAnchorMs = anchor,
      tailAnchorMs = anchor,
      mixInMs = mixIn,
      mixOutMs = mixOut,
      firstSoundMs = firstSound,
      lastSoundMs = lastSound,
      gridTrusted = trusted,
    )

  private fun assertOnGrid(ms: Long, anchor: Double, period: Double, tolerance: Double = 2.0) {
    val off = (((ms - anchor) % period) + period) % period
    assertTrue("$ms is ${minOf(off, period - off)} ms off the grid", minOf(off, period - off) <= tolerance)
  }

  @Test
  fun closeTemposBeatMatchFromTheOutroOnABar() {
    val plan = AutomixPlanner.plan(track(), track(bpm = 124f), positionMs = 60_000, fadeMs = 5_000)!!
    assertEquals(Style.BEAT_MATCH, plan.style)
    assertEquals(182_250L, plan.triggerMs)
    assertEquals(120f / 124f, plan.incomingSpeed, 0.0001f)
    // The blend ends before the outgoing stream does.
    assertTrue(plan.triggerMs + plan.overlapMs <= 199_700)
    // Close tempos get the long blend: 8 bars.
    assertTrue("${plan.overlapMs}", plan.overlapMs >= 16_000)
  }

  @Test
  fun incomingIntroPlaysUnderTheOutroAndItsBodyArrivesOnTheCue() {
    val incoming = track(bpm = 120f, mixIn = 26_250)
    val plan = AutomixPlanner.plan(track(), incoming, positionMs = 60_000, fadeMs = 5_000)!!
    assertEquals(Style.BEAT_MATCH, plan.style)
    // At speed 1 the incoming body (26.25 s) lands on the cue, where the next song takes over.
    assertEquals(26_250L - (plan.overlapMs * plan.bassSwapAt).toLong(), plan.incomingStartMs)
    assertOnGrid(plan.incomingStartMs, 250.0, 2000.0)
  }

  @Test
  fun beatsLineUpThroughTheWholeBlend() {
    val out = track(bpm = 126f, anchor = 410, mixOut = null, lastSound = 199_500)
    val incoming = track(bpm = 122f, anchor = 95, mixIn = 15_833)
    val plan = AutomixPlanner.plan(out, incoming, positionMs = 30_000, fadeMs = 5_000)!!
    assertEquals(Style.BEAT_MATCH, plan.style)
    val outBar = 60_000.0 / 126 * 4
    val inBar = 60_000.0 / 122 * 4
    assertOnGrid(plan.triggerMs, 410.0, outBar, 1.0)
    assertOnGrid(plan.incomingStartMs, 95.0, inBar, 1.0)
    // At every outgoing beat of the blend the incoming song is on a beat too.
    var t = 0.0
    while (t <= plan.overlapMs) {
      val inPos = plan.incomingStartMs + t * plan.incomingSpeed
      assertOnGrid(inPos.toLong(), 95.0, 60_000.0 / 122, 2.0)
      t += 60_000.0 / 126
    }
  }

  @Test
  fun noOutroMeansTheLatestWholeBlendBeforeTheEnd() {
    val plan =
      AutomixPlanner.plan(track(mixOut = null), track(), positionMs = 60_000, fadeMs = 5_000)!!
    assertEquals(Style.BEAT_MATCH, plan.style)
    assertTrue(plan.triggerMs + plan.overlapMs <= 198_000)
    assertTrue(plan.triggerMs + plan.overlapMs > 198_000 - 2_000)
    assertOnGrid(plan.triggerMs, 250.0, 2000.0)
  }

  @Test
  fun farTemposGetALongFilteredFadeTheirDrumsNeverTogether() {
    val plan = AutomixPlanner.plan(track(), track(bpm = 90f), positionMs = 60_000, fadeMs = 6_000)!!
    assertEquals(Style.SMOOTH, plan.style)
    assertEquals(1f, plan.incomingSpeed)
    assertEquals(AutomixPlanner.FILTERED_BLEND_MS, plan.overlapMs)
    // The outgoing song is dull (drums and highs under the low-pass) before the next one is up.
    val early = AutomixPlanner.mixAt(plan, 0.3f)
    assertTrue(early.outLowPass > 0.5f)
    assertTrue(early.inGain < 0.2f)
    // One bassline at a time.
    for (i in 0..100) {
      val m = AutomixPlanner.mixAt(plan, i / 100f)
      assertTrue(m.outBassCut + m.inBassCut >= 0.99f)
    }
  }

  @Test
  fun octaveTemposStillMatch() {
    val plan = AutomixPlanner.plan(track(bpm = 140f), track(bpm = 71f), 60_000, 5_000)!!
    assertEquals(Style.BEAT_MATCH, plan.style)
    assertEquals(140f / 142f, plan.incomingSpeed, 0.0001f)
  }

  @Test
  fun weakBeatOrUnmeasuredGridGoesSmooth() {
    assertEquals(
      Style.SMOOTH,
      AutomixPlanner.plan(track(), track(confidence = 0.1f), 60_000, 5_000)!!.style,
    )
    assertEquals(
      Style.SMOOTH,
      AutomixPlanner.plan(track(), track(trusted = false), 60_000, 5_000)!!.style,
    )
  }

  @Test
  fun smoothSkipsTrailingAndLeadingSilence() {
    val out = track(confidence = 0f, mixOut = null, lastSound = 190_000)
    val plan = AutomixPlanner.plan(out, track(firstSound = 1_200), 60_000, 5_000)!!
    assertEquals(Style.SMOOTH, plan.style)
    assertEquals(185_000L, plan.triggerMs)
    assertEquals(1_200L, plan.incomingStartMs)
  }

  @Test
  fun lateReplanShrinksTheBlendInWholeBars() {
    val plan = AutomixPlanner.plan(track(), track(), positionMs = 191_000, fadeMs = 5_000)!!
    assertEquals(Style.BEAT_MATCH, plan.style)
    assertTrue(plan.triggerMs >= 192_000)
    assertTrue(plan.triggerMs + plan.overlapMs <= 199_700)
    assertEquals(0.0, (plan.overlapMs / 2000.0) % 1.0, 0.001)
  }

  @Test
  fun tooLateForAnything() {
    assertNull(AutomixPlanner.plan(track(), track(), positionMs = 198_800, fadeMs = 5_000))
  }

  @Test
  fun clashingKeysKeepTheLongBlendWithTheNextSongThinUntilTheSwap() {
    val a = track(mixOut = 166_250).copy(keyPitchClass = 0, keyIsMinor = false) // C
    val b = track(mixIn = 18_250).copy(keyPitchClass = 6, keyIsMinor = false) // F#
    assertFalse(AutomixPlanner.keysCompatible(a, b)!!)
    val plan = AutomixPlanner.plan(a, b, 60_000, 5_000)!!
    assertTrue("${plan.overlapMs}", plan.overlapMs >= 16_000)
    assertTrue(AutomixPlanner.mixAt(plan, 0.2f).inBassCut > 0.99f)
    // A minor and C major are relative keys.
    assertTrue(
      AutomixPlanner.keysCompatible(
        a,
        track().copy(keyPitchClass = 9, keyIsMinor = true),
      )!!
    )
  }

  @Test
  fun djMixSwapsBassOnABarAndKeepsLoudnessInCheck() {
    val plan = AutomixPlanner.plan(track(), track(), 60_000, 5_000)!!
    val beats = Math.round(plan.overlapMs / 500.0)
    assertEquals(0.0, (plan.bassSwapAt * beats / 4.0) % 1.0, 0.001)
    val start = AutomixPlanner.mixAt(plan, 0f)
    assertEquals(1f, start.outGain, 0.001f)
    assertEquals(0f, start.inGain, 0.001f)
    assertEquals(1f, start.inBassCut, 0.001f)
    assertEquals(0f, start.outBassCut, 0.001f)
    val end = AutomixPlanner.mixAt(plan, 1f)
    // The outgoing song ends the blend on its floor (no bass), the next one whole.
    assertEquals(plan.tailFill, end.outGain, 0.001f)
    assertEquals(1f, end.inGain, 0.001f)
    assertEquals(0f, end.inBassCut, 0.001f)
    assertEquals(1f, end.outBassCut, 0.001f)
    for (i in 0..100) {
      val p = i / 100f
      val m = AutomixPlanner.mixAt(plan, p)
      // One bassline at a time: their crossover is equal-power, never two at full.
      val outBass = m.outGain * (1 - m.outBassCut)
      val inBass = m.inGain * (1 - m.inBassCut)
      assertTrue("both basslines at $p: $outBass + $inBass", outBass * outBass + inBass * inBass <= 1.05f)
      assertTrue("level hole at $p", m.outGain + m.inGain >= 0.9f)
    }
  }

  @Test
  fun sixMinuteSongNeverMixesOutMidSong() {
    // A file cut short at 3:02 once made the analysis think the song ended there.
    val out = track(durationMs = 360_000, mixOut = 180_250, lastSound = 182_000)
    for (incoming in listOf(track(), track(bpm = 90f), null)) {
      val plan = AutomixPlanner.plan(out, incoming, positionMs = 30_000, fadeMs = 6_000)!!
      assertTrue("${plan.style} at ${plan.triggerMs}", plan.triggerMs >= 300_000)
      assertTrue(plan.triggerMs + plan.overlapMs <= 359_700)
    }
    // A real outro in the last minute is used.
    val real = AutomixPlanner.plan(track(durationMs = 360_000, mixOut = 330_250, lastSound = 358_000), track(), 30_000, 6_000)!!
    assertEquals(330_250L, real.triggerMs)
  }

  @Test
  fun shortSongKeepsItsLastQuarterRule() {
    val out = track(durationMs = 120_000, mixOut = 40_250, lastSound = 118_000)
    val plan = AutomixPlanner.plan(out, track(), positionMs = 10_000, fadeMs = 5_000)!!
    assertTrue(plan.triggerMs >= 90_000)
  }

  @Test
  fun theNextSongComesInLayersAndIsWholeByTheCue() {
    val long = AutomixPlanner.plan(track(), track(), 60_000, 5_000)!!
    // No voices known: the cue halfway, on a bar.
    assertEquals(16f / 32f, long.bassSwapAt, 0.0001f)
    // Its mids first, thin (high-passed); its bass not before bar 3.
    val early = AutomixPlanner.mixAt(long, 0.15f)
    assertTrue("${early.inGain}", early.inGain > 0.1f)
    assertTrue(early.inHighPass > 0.5f)
    assertEquals(1f, early.inBassCut, 0.001f)
    // Whole by the cue (bar 4 and a bit).
    val after = AutomixPlanner.mixAt(long, 0.55f)
    assertEquals(1f, after.inGain, 0.01f)
    assertEquals(0f, after.inHighPass, 0.01f)
    assertEquals(0f, after.inBassCut, 0.01f)
    // The outgoing highs dulled in the second half, open again by the end.
    assertTrue(AutomixPlanner.mixAt(long, 0.7f).outLowPass > 0.3f)
    assertEquals(0f, AutomixPlanner.mixAt(long, 1f).outLowPass, 0.01f)
  }

  @Test
  fun theCueComesAfterTheOutgoingSongsLastLine() {
    val out = track().copy(lastVocalMs = 177_000)
    val plan = AutomixPlanner.plan(out, track(), 60_000, 5_000)!!
    val cueMs = plan.triggerMs + plan.overlapMs * plan.bassSwapAt
    assertTrue("cue at $cueMs", cueMs >= 177_000)
    assertEquals(0.0, (plan.bassSwapAt * Math.round(plan.overlapMs / 500.0) / 4.0) % 1.0, 0.001)
  }

  @Test
  fun withoutBeatSyncTwoBeatSongsGetALongFilteredBlendOnABar() {
    val plan =
      AutomixPlanner.plan(track(), track(bpm = 122f), positionMs = 60_000, fadeMs = 5_000, beatSync = false)!!
    assertEquals(Style.SMOOTH, plan.style)
    assertTrue(plan.filters)
    assertTrue("${plan.overlapMs}", plan.overlapMs >= AutomixPlanner.FILTERED_BLEND_MS)
    assertEquals(1f, plan.incomingSpeed, 0f)
    // In the outro, on a bar, and over before the song ends.
    assertOnGrid(plan.triggerMs, 250.0, 2_000.0)
    assertTrue(plan.triggerMs >= 140_000)
    assertTrue(plan.triggerMs + plan.overlapMs <= 199_700)
    // One bassline at a time: swapped in the middle.
    assertEquals(0f, AutomixPlanner.mixAt(plan, 0.2f).outBassCut, 0.001f)
    assertEquals(1f, AutomixPlanner.mixAt(plan, 0.2f).inBassCut, 0.001f)
    assertEquals(1f, AutomixPlanner.mixAt(plan, 0.8f).outBassCut, 0.001f)
    assertEquals(0f, AutomixPlanner.mixAt(plan, 0.8f).inBassCut, 0.001f)
    // A ballad keeps the user's fade, unfiltered.
    val ballad =
      AutomixPlanner.plan(track(confidence = 0f), track(), 60_000, 5_000, beatSync = false)!!
    assertEquals(5_000L, ballad.overlapMs)
    assertFalse(ballad.filters)
  }

  @Test
  fun aSongIsNeverStartedHalfwayThrough() {
    // A 6-minute next song whose analysis put the end of its intro 3 minutes in.
    val next = track(durationMs = 360_000, mixIn = 180_250, firstSound = 0)
    val plan = AutomixPlanner.plan(track(), next, positionMs = 60_000, fadeMs = 5_000)!!
    assertTrue("starts at ${plan.incomingStartMs}", plan.incomingStartMs <= AutomixPlanner.MAX_MIX_IN_MS)
    // Same for a first sound far in.
    val late = track(durationMs = 360_000, mixIn = null, firstSound = 200_000)
    val p2 = AutomixPlanner.plan(track(), late, positionMs = 60_000, fadeMs = 5_000)!!
    assertTrue("starts at ${p2.incomingStartMs}", p2.incomingStartMs <= AutomixPlanner.MAX_MIX_IN_MS)
    // And the 6-minute song itself is not left at 3 minutes.
    val six = track(durationMs = 360_000, mixOut = 180_250, lastSound = 358_000)
    val p3 = AutomixPlanner.plan(six, track(), positionMs = 60_000, fadeMs = 5_000)!!
    assertTrue("leaves at ${p3.triggerMs}", p3.triggerMs >= 300_000)
  }

  @Test
  fun smoothWithBeatsThinsTheDrumsButBalladsStayClean() {
    val beats = AutomixPlanner.plan(track(), track(bpm = 90f), 60_000, 6_000)!!
    assertTrue(beats.filters)
    assertTrue(AutomixPlanner.mixAt(beats, 0.9f).outLowPass > 0.3f)
    // Highs leave with the outgoing song: no high-pass that would leave only its hi-hats.
    assertEquals(0f, AutomixPlanner.mixAt(beats, 0.9f).outHighPass, 0f)
    val ballad = AutomixPlanner.plan(track(confidence = 0f), track(confidence = 0f), 60_000, 6_000)!!
    assertFalse(ballad.filters)
    assertEquals(0f, AutomixPlanner.mixAt(ballad, 0.9f).outLowPass, 0f)
  }

  @Test
  fun bestNextIsMovedUpOnlyWhenClearlyBetter() {
    val out = track(bpm = 124f).copy(keyPitchClass = 9, keyIsMinor = true) // A minor
    val far = track(bpm = 92f)
    val close = track(bpm = 125f).copy(keyPitchClass = 0, keyIsMinor = false) // C major
    // The next one only crossfades; the third beat-matches in a relative key.
    assertEquals(2, AutomixPlanner.pickBestNext(out, listOf(far, null, close, far)))
    // The next one already beat-matches: the order is kept.
    assertNull(AutomixPlanner.pickBestNext(out, listOf(track(bpm = 122f), close)))
    // Nothing better: kept.
    assertNull(AutomixPlanner.pickBestNext(out, listOf(far, null, far)))
  }

  @Test
  fun twoVoicesAreNeverLaidOverEachOther() {
    // The outgoing song sings until 188 s: the blend's swap (after which it fades) comes after.
    val singer = track(mixOut = 166_250).copy(lastVocalMs = 188_000)
    val plan = AutomixPlanner.plan(singer, track(), 60_000, 5_000)!!
    val swapMs = plan.triggerMs + plan.bassSwapAt * plan.overlapMs
    assertTrue("swap at $swapMs before the last line", swapMs >= 188_000 - 1)
    // The next song's first line comes once it has taken over, not under the outgoing one.
    val next = track(mixIn = 30_250).copy(firstVocalMs = 12_000)
    val p2 = AutomixPlanner.plan(track(), next, 60_000, 5_000)!!
    val takenOver = p2.incomingStartMs + p2.bassSwapAt * p2.overlapMs * p2.incomingSpeed
    assertTrue("its first line at 12 s, it takes over at $takenOver", takenOver <= 12_000 + 1)
  }
}
