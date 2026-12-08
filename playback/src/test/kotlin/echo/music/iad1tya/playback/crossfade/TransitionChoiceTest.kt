package echo.music.iad1tya.playback.crossfade

import echo.music.iad1tya.playback.audio.SongStructure
import echo.music.iad1tya.playback.audio.SongStructure.Kind
import echo.music.iad1tya.playback.audio.SongStructure.Section
import echo.music.iad1tya.playback.crossfade.AutomixPlanner.Style
import echo.music.iad1tya.playback.crossfade.AutomixPlanner.Track
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The transition chosen per pair from both songs' sections and voices. */
class TransitionChoiceTest {

  /** 120 BPM: a beat 500 ms, a bar 2 s, a phrase (8 bars) 16 s; bars at 250 + k * 2000. */
  private fun track(
    bpm: Float = 120f,
    durationMs: Long = 200_250,
    sections: List<Section>? = null,
    firstVocal: Long? = null,
    lastVocal: Long? = null,
    mixOut: Long? = null,
  ) =
    Track(
      bpm = bpm,
      confidence = 0.9f,
      firstBeatOffsetMs = 250,
      durationMs = durationMs,
      downbeatOffsetMs = 250,
      headAnchorMs = 250,
      tailAnchorMs = 250,
      mixOutMs = mixOut,
      firstSoundMs = 0,
      lastSoundMs = durationMs - 200,
      firstVocalMs = firstVocal,
      lastVocalMs = lastVocal,
      sections = sections,
    )

  /** A radio edit: intro 16 s, drop, body, breakdown, drop, body to a 2 s end. */
  private val radioEdit =
    listOf(
      Section(0, 16_250, Kind.INTRO, 40),
      Section(16_250, 32_250, Kind.DROP, 95),
      Section(32_250, 96_250, Kind.BODY, 90),
      Section(96_250, 128_250, Kind.BREAKDOWN, 45),
      Section(128_250, 144_250, Kind.DROP, 95),
      Section(144_250, 192_250, Kind.BODY, 92),
      Section(192_250, 200_250, Kind.OUTRO, 10),
    )

  @Test
  fun aRadioEditBlendsOnItsLastWholePhraseNeverInsideOne() {
    for (lastVocal in listOf(190_000L, 192_200L)) {
      val out = track(sections = radioEdit, lastVocal = lastVocal)
      val next = track(sections = radioEdit, firstVocal = 20_000)
      val plan = AutomixPlanner.plan(out, next, positionMs = 100_000, fadeMs = 8_000, tailRoomMs = 7_000)!!
      assertEquals(plan.reason, Style.BEAT_MATCH, plan.style)
      // The last whole phrase (8 bars from 176.25 s), the next drop as it ends.
      assertEquals(176_250L, plan.triggerMs)
      assertEquals(16_000L, plan.overlapMs)
      assertEquals(16_250.0, plan.incomingStartMs + plan.overlapMs * plan.incomingSpeed.toDouble(), 1.0)
    }
  }

  @Test
  fun aLateBreakdownCarriesTheBlendIntoTheNextDrop() {
    val sections =
      listOf(
        Section(0, 16_250, Kind.INTRO, 40),
        Section(16_250, 32_250, Kind.DROP, 95),
        Section(32_250, 144_250, Kind.BODY, 90),
        Section(144_250, 176_250, Kind.BREAKDOWN, 45),
        Section(176_250, 192_250, Kind.DROP, 95),
        Section(192_250, 200_250, Kind.OUTRO, 10),
      )
    val out = track(sections = sections, lastVocal = 192_000)
    val longIntro = listOf(Section(0, 40_250, Kind.INTRO, 40), Section(40_250, 56_250, Kind.DROP, 95), Section(56_250, 200_250, Kind.BODY, 90))
    val next = track(sections = longIntro, firstVocal = 45_000)
    val plan = AutomixPlanner.plan(out, next, positionMs = 100_000, fadeMs = 8_000, tailRoomMs = 7_000)!!
    assertTrue(plan.reason, plan.reason.contains("breakdown"))
    // The whole breakdown (64 beats, 32 s), the next song's drop where it ends.
    assertEquals(144_250L, plan.triggerMs)
    assertEquals(32_000L, plan.overlapMs)
    assertEquals(8_250L, plan.incomingStartMs)
  }

  @Test
  fun aCleanOutroStillGetsTheLongBlend() {
    val sections = radioEdit.dropLast(2) + Section(144_250, 168_250, Kind.BODY, 92) + Section(168_250, 200_250, Kind.OUTRO, 50)
    val out = track(sections = sections, lastVocal = 160_000, mixOut = 168_250)
    val next = track(sections = radioEdit, firstVocal = 40_000)
    val plan = AutomixPlanner.plan(out, next, positionMs = 100_000, fadeMs = 8_000, tailRoomMs = 7_000)!!
    assertEquals(plan.reason, Style.BEAT_MATCH, plan.style)
    assertEquals(null, plan.outLoop)
  }

  @Test
  fun farTemposAndAVoiceToTheEndCutOnTheOne() {
    val hot = listOf(Section(0, 64_250, Kind.DROP, 95), Section(64_250, 200_250, Kind.BODY, 90))
    val out = track(sections = radioEdit, lastVocal = 190_000)
    val next = track(bpm = 92f, sections = hot, firstVocal = 500)
    val plan = AutomixPlanner.plan(out, next, positionMs = 100_000, fadeMs = 8_000, tailRoomMs = 7_000)!!
    // Tempos apart and a verse to the end: nothing is laid over anything — a blend of a rap pair
    // gave the two voices at once, and it was heard. Cut on the one, at the phrase's end.
    assertEquals(plan.reason, Style.CUT, plan.style)
    assertTrue("${plan.triggerMs}", plan.triggerMs <= 192_250L)
    assertTrue("${plan.overlapMs} ms", plan.overlapMs <= 1_000L)
  }

  /** Smart Crossmix's manual styles: the next song's drop still lands on the planner's cue. */
  @Test
  fun everyManualStyleLandsTheDropWhereThePlannerPutIt() {
    val out = track(sections = radioEdit, lastVocal = 190_000L)
    val next = track(sections = radioEdit, firstVocal = 20_000)
    for (flavour in AutomixPlanner.Flavour.entries.filter { it != AutomixPlanner.Flavour.NONE }) {
      val plan = AutomixPlanner.planStyled(out, next, 100_000, 8_000, flavour, 32, tailRoomMs = 7_000)!!
      assertEquals(flavour, plan.flavour)
      // On the cue the next song is at its drop (16.25 s), the outgoing one on its phrase boundary.
      val cue = plan.overlapMs * plan.bassSwapAt.toDouble()
      assertEquals("$flavour", 16_250.0, plan.incomingStartMs + cue * plan.incomingSpeed, 2.0)
      assertEquals("$flavour", 192_250.0, plan.triggerMs + cue, 2.0)
      assertTrue("$flavour ends in the song", plan.triggerMs + plan.overlapMs <= 200_250 - 1_500)
      for (k in 0..100) {
        val m = AutomixPlanner.mixAt(plan, k / 100f)
        for (v in listOf(m.outGain, m.inGain, m.outBassCut, m.inBassCut, m.outHighPass, m.inHighPass, m.outMidCut, m.inMidCut, m.outTapeRate)) {
          assertTrue("$flavour at $k: $m", v.isFinite() && v >= 0f && v <= 1.2f)
        }
      }
    }
    // Auto is the planner's own transition.
    assertEquals(
      AutomixPlanner.plan(out, next, 100_000, 8_000, tailRoomMs = 7_000),
      AutomixPlanner.planStyled(out, next, 100_000, 8_000, AutomixPlanner.Flavour.NONE, 32, tailRoomMs = 7_000),
    )
  }

  @Test
  fun everyStyleCanBeAskedFor() {
    val out = track(sections = radioEdit, lastVocal = 176_000)
    val next = track(bpm = 122f, sections = radioEdit, firstVocal = 20_000)
    for (style in listOf(Style.BEAT_MATCH, Style.LOOP_ROLL, Style.CUT, Style.ECHO_OUT)) {
      val plan = AutomixPlanner.plan(out, next, 100_000, 8_000, tailRoomMs = 7_000, force = style)
      assertNotNull("$style", plan)
      assertEquals(style, plan!!.style)
      assertTrue("$style ends before the song: ${plan.triggerMs + plan.overlapMs}", plan.triggerMs + plan.overlapMs - (plan.outLoop?.extraMs ?: 0.0) <= 200_250)
    }
  }

  @Test
  fun theSectionsOfASyntheticSong() {
    // 120 BPM, 100 ms blocks: intro (no bass) 16 bars, body 32, breakdown 16, body 16, outro 8.
    val barBlocks = 20
    val plan = listOf(16 to 0, 32 to 2, 16 to 1, 16 to 2, 8 to 0)
    val low = ArrayList<Float>()
    val all = ArrayList<Float>()
    val high = ArrayList<Float>()
    for ((bars, kind) in plan) for (i in 0 until bars * barBlocks) {
      val wobble = (0.05 * sin(i * 0.7)).toFloat()
      when (kind) {
        0 -> { low += 0.02f + wobble * 0.1f; all += 0.2f + wobble; high += 0.2f }
        1 -> { low += 0.05f; all += 0.35f + wobble; high += 0.25f }
        else -> { low += 0.6f + wobble; all += 0.8f + wobble; high += 0.4f }
      }
    }
    val s = SongStructure.analyze(low.toFloatArray(), all.toFloatArray(), high.toFloatArray(), 120f, 0.0, 176_000)!!
    assertEquals(s.toString(), listOf(Kind.INTRO, Kind.DROP, Kind.BODY, Kind.BREAKDOWN, Kind.DROP, Kind.BODY, Kind.OUTRO), s.map { it.kind })
    assertEquals(32_000L, s[1].startMs)
    assertEquals(96_000L, s[3].startMs)
    assertEquals(128_000L, s[4].startMs)
    assertEquals(160_000L, s.last().startMs)
    assertEquals(SongStructure.decode(SongStructure.encode(s)), s)
  }
}

/** A sung song is left between two of its parts (verse, chorus), never inside one. */
class PartExitTest {

  private fun rap(parts: List<SongStructure.Part>?, bpm: Float = 90f) =
    Track(
      bpm = bpm,
      confidence = 0.9f,
      firstBeatOffsetMs = 250,
      durationMs = 200_250,
      downbeatOffsetMs = 250,
      headAnchorMs = 250,
      tailAnchorMs = 250,
      firstSoundMs = 0,
      lastSoundMs = 200_050,
      firstVocalMs = 2_000,
      lastVocalMs = 195_000,
      // One loud body from the first verse to the end, as the loudness reads a rap song.
      sections = listOf(Section(0, 8_250, Kind.INTRO, 40), Section(8_250, 200_250, Kind.BODY, 90)),
      parts = parts,
    )

  private val next = Track(bpm = 92f, confidence = 0.9f, firstBeatOffsetMs = 250, durationMs = 180_000, downbeatOffsetMs = 250, headAnchorMs = 250, tailAnchorMs = 250, firstSoundMs = 0, lastSoundMs = 179_000, firstVocalMs = 9_000)

  /** Verse, chorus, verse, chorus, verse, chorus (the choruses repeat). */
  private val verses =
    listOf(
      SongStructure.Part(0, 40_250, 40),
      SongStructure.Part(40_250, 62_250, 92),
      SongStructure.Part(62_250, 102_250, 45),
      SongStructure.Part(102_250, 124_250, 90),
      SongStructure.Part(124_250, 164_250, 50),
      SongStructure.Part(164_250, 186_250, 91),
      SongStructure.Part(186_250, 200_250, 30),
    )

  @Test
  fun aRapSongIsLeftAsItsSecondToLastChorusEnds() {
    val out = rap(verses)
    val plan = AutomixPlanner.plan(out, next, positionMs = 60_000, fadeMs = 8_000, tailRoomMs = 7_000)!!
    assertEquals(plan.reason, Style.ECHO_OUT, plan.style)
    // The echoed beat ends the chorus: the exit is where the lead-in ends.
    val bar = 4 * 60_000.0 / 90
    val exit = plan.triggerMs + plan.overlapMs * plan.bassSwapAt
    assertTrue("exit at $exit, the chorus ends at 124250", kotlin.math.abs(exit - 124_250) <= bar / 2 + 1)
  }

  @Test
  fun pastItsSecondToLastChorusItIsLeftAsTheLastOneEnds() {
    val plan = AutomixPlanner.plan(rap(verses), next, positionMs = 130_000, fadeMs = 8_000, tailRoomMs = 7_000)!!
    val bar = 4 * 60_000.0 / 90
    val exit = plan.triggerMs + plan.overlapMs * plan.bassSwapAt
    assertTrue("exit at $exit, the last chorus ends at 186250", kotlin.math.abs(exit - 186_250) <= bar / 2 + 1)
  }

  @Test
  fun withNoChorusItIsLeftOnItsLastChangeOfSound() {
    val flat = verses.map { it.copy(repeat = 40) }
    val plan = AutomixPlanner.plan(rap(flat), next, positionMs = 60_000, fadeMs = 8_000, tailRoomMs = 7_000)!!
    val bar = 4 * 60_000.0 / 90
    val exit = plan.triggerMs + plan.overlapMs * plan.bassSwapAt
    assertTrue("exit at $exit, on a part's end", verses.dropLast(1).any { kotlin.math.abs(exit - it.endMs) <= bar / 2 + 1 })
  }

  @Test
  fun thePartsSurviveTheStoredSections() {
    val secs = listOf(Section(0, 8_250, Kind.INTRO, 40), Section(8_250, 200_250, Kind.BODY, 90))
    val s = SongStructure.encode(secs, verses)
    assertEquals(secs, SongStructure.decode(s))
    assertEquals(verses, SongStructure.decodeParts(s))
    assertEquals(null, SongStructure.decodeParts(SongStructure.encode(secs)))
  }

  @Test
  fun theSoundOfASongGivesItsParts() {
    // Two sounds taking turns every 24 s: A (a 220 Hz tone) and B (a 330 Hz + 3 kHz chord).
    val rate = 16_000
    val f = SongStructure.Features(rate)
    val n = rate * 192
    val x = FloatArray(n) { i ->
      val t = i.toDouble() / rate
      val b = ((t / 24).toInt() % 2) == 1
      (if (b) 0.3 * sin(2 * Math.PI * 330 * t) + 0.2 * sin(2 * Math.PI * 3_000 * t) else 0.5 * sin(2 * Math.PI * 220 * t)).toFloat()
    }
    f.add(x)
    val parts = SongStructure.parts(f, 120f, 0.0, 192_000)
    assertNotNull(parts)
    // Boundaries every 24 s (on the bar), within a bar.
    val inner = parts!!.dropLast(1).map { it.endMs }
    assertTrue("boundaries $inner", inner.isNotEmpty() && inner.all { b -> (1..7).any { k -> kotlin.math.abs(b - k * 24_000L) <= 2_000 } })
    // Each sound comes back: every whole part repeats.
    assertTrue("repeats ${parts.map { it.repeat }}", parts.drop(1).dropLast(1).all { it.repeat >= SongStructure.CHORUS_REPEAT })
  }
}
