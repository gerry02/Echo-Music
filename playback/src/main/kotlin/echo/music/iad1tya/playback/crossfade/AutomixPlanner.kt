package echo.music.iad1tya.playback.crossfade

import echo.music.iad1tya.playback.audio.BeatAnalyzer
import echo.music.iad1tya.playback.audio.SongStructure
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.ln
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Decides how one song hands over to the next, from the beat analysis of both. Pure: no player, so
 * every rule is covered by unit tests.
 *
 * Two styles. When both songs have a clear beat and tempos within [MAX_TEMPO_CHANGE], a DJ blend:
 * the incoming song is time-stretched to the outgoing tempo, both start on the first beat of a bar,
 * the incoming intro plays over the outgoing outro, and the basslines swap on a bar in the middle.
 * Otherwise a smooth equal-power crossfade, still placed where the outgoing song's body ends and
 * past the incoming song's leading silence.
 */
object AutomixPlanner {

  /** Largest time stretch of the incoming song; beyond it the change of tempo is audible. */
  const val MAX_TEMPO_CHANGE = 0.08f
  /**
   * The least confidence a grid needs to be mixed on. The analyser caps it at 0.2 when the beats
   * are right but it cannot tell the beat from the off-beat (a half-beat ambiguity); those songs
   * have a real grid, and the blend's own beat alignment measures them again where the mix is, so
   * refusing them left most of a techno playlist as plain crossfades.
   */
  const val MIN_CONFIDENCE = 0.2f
  /** Club tempos (house, EDM, techno): a dance track has one and a drop. */
  private val DANCE_BPM = 115f..140f
  private const val MAX_BLEND_MS = 32_000.0
  /** A long blend (16 bars) when the outgoing song's outro holds one. */
  private const val MAX_LONG_BLEND_MS = 48_000.0
  /**
   * The shortest a beat-matched blend may be: four bars. Below that it is not a blend but a snatch
   * (three seconds of the two songs together, heard as "the change was very fast"), and a cut or an
   * echo — both planned by [choose] — say the same thing on the beat.
   */
  private const val MIN_BLEND_BEATS = 16
  /** A blend never starts earlier than this before the end, nor in the first 3/4 of a short song. */
  const val MAX_MIX_LEAD_MS = 60_000L
  /** Trailing silence longer than this is taken for an analysis error, not silence. */
  private const val MAX_TRAILING_SILENCE_MS = 20_000L
  /** Room kept before the outgoing stream's real end. */
  private const val END_MARGIN_MS = 300L
  private const val MIN_SMOOTH_MS = 1_500L
  /**
   * How much of the outgoing song must be left before a blend may start: a blend dropped within a
   * bar of the position the listener is at is a blend dropped on top of a seek (they land in the
   * last seconds, and the two songs meet at an arbitrary point of the phrase, which sounds out of
   * time).
   */
  private const val MIN_BLEND_ROOM_MS = 3_000L
  /** How long the incoming song takes to return to its own tempo after a blend: 8 bars. */
  private const val RESTORE_BEATS = 32
  /**
   * The furthest into the next song a blend may start it (past its intro): a "mix in" later than
   * this, or than [MAX_MIX_IN_SHARE] of the song, is an analysis error, not an intro.
   */
  const val MAX_MIX_IN_MS = 45_000L
  private const val MAX_MIX_IN_SHARE = 0.2

  data class Track(
    val bpm: Float,
    val confidence: Float,
    val firstBeatOffsetMs: Long,
    val durationMs: Long,
    val downbeatOffsetMs: Long? = null,
    val headAnchorMs: Long? = null,
    val tailAnchorMs: Long? = null,
    val mixInMs: Long? = null,
    val mixOutMs: Long? = null,
    val firstSoundMs: Long? = null,
    val lastSoundMs: Long? = null,
    val keyPitchClass: Int? = null,
    val keyIsMinor: Boolean? = null,
    /** False when the beat positions were not measured on the stream that plays. */
    val gridTrusted: Boolean = true,
    /** Where the first voice (singing, rap) starts; null when not known. */
    val firstVocalMs: Long? = null,
    /** Where the last voice ends; null when not known. */
    val lastVocalMs: Long? = null,
    /** The song's sections (intro, drops, breakdowns, outro), when its whole length was analysed. */
    val sections: List<SongStructure.Section>? = null,
    /** Its verses and choruses from its sound ([SongStructure.parts]), when its whole length was analysed. */
    val parts: List<SongStructure.Part>? = null,
    /** Where its drums are established ([SongStructure.drumsInMs]), when its whole length was analysed. */
    val drumsInMs: Long? = null,
  ) {
    /**
     * The first drop near the start: where its intro (or the breakdown after a short hot opening)
     * ends. A song that opens at full power for a few bars and then breaks down has its real drop
     * after that breakdown: landing the opening on the cue would let the energy fall right after.
     */
    val dropMs: Long?
      get() =
        sections
          ?.firstOrNull { it.kind == SongStructure.Kind.DROP && it.startMs >= 4 * 4 * periodMs }
          ?.startMs
          ?.takeIf { it <= minOf(MAX_DROP_MS, (durationMs * 0.4).toLong()) }

    /** Where the last full-power section ends (the outro or the song's end follows). */
    val lastPowerEndMs: Long?
      get() =
        sections
          ?.lastOrNull { it.kind == SongStructure.Kind.BODY || it.kind == SongStructure.Kind.DROP }
          ?.endMs
          ?.takeIf { it >= durationMs * 0.6 }

    /** The last breakdown, when it comes late enough to leave the song there. */
    val lateBreakdownMs: Long?
      get() =
        sections
          ?.lastOrNull { it.kind == SongStructure.Kind.BREAKDOWN }
          ?.startMs
          ?.takeIf { it >= durationMs * LATE_BREAKDOWN_SHARE }

    /** Starts at full power: no intro to blend over. */
    val startsHot: Boolean
      get() = sections?.firstOrNull()?.let { it.kind != SongStructure.Kind.INTRO || it.endMs - it.startMs < 4 * 4 * periodMs } == true

    val periodMs: Double
      get() = 60_000.0 / bpm

    /** A voice (singing, rap) in its last or first seconds: a sung song, not a dance track. */
    val sung: Boolean
      get() = lastVocalMs?.let { it > durationMs - TAIL_WINDOW_MS + 1_000 } == true ||
        firstVocalMs?.let { it < HEAD_WINDOW_MS - 1_000 } == true

    val hasBeat: Boolean
      get() = gridTrusted && bpm > 0f && confidence >= MIN_CONFIDENCE

    /**
     * A dance track (house, EDM, techno), sung or not: a club tempo and a drop. Two of them are
     * blended on the beat like a DJ does, voices kept apart by the blend's placement and EQ; the
     * sung song's echo out is for when no such blend fits ("sulla playlist EDM mai un blend serio").
     */
    val dance: Boolean
      get() = hasBeat && bpm in DANCE_BPM && sections?.any { it.kind == SongStructure.Kind.DROP } == true

    /** A downbeat to build the bar grid near the start / the end from. */
    val headBars: Double
      get() = (headAnchorMs ?: downbeatOffsetMs ?: firstBeatOffsetMs).toDouble()

    val tailBars: Double
      get() = (tailAnchorMs ?: downbeatOffsetMs ?: firstBeatOffsetMs).toDouble()

    /** Where the audio really ends; a "last sound" far from the end is not believed. */
    val audibleEndMs: Double
      get() =
        (lastSoundMs?.takeIf { it >= durationMs - MAX_TRAILING_SILENCE_MS } ?: durationMs)
          .coerceAtMost(durationMs)
          .toDouble()

    /** The earliest a blend out of this song may start: inside its last minute (or quarter). */
    val earliestMixOutMs: Double
      get() = (durationMs - minOf(MAX_MIX_LEAD_MS.toDouble(), durationMs * 0.25)).coerceAtLeast(0.0)

    /** The outro start, when it lies where an outro can be. */
    val trustedMixOutMs: Long?
      get() = mixOutMs?.takeIf { it >= earliestMixOutMs && it < durationMs }

    /** The intro end, when it lies where an intro can end: a mix never starts mid-song. */
    val trustedMixInMs: Long?
      get() =
        mixInMs?.takeIf {
          it in 0..MAX_MIX_IN_MS && (durationMs <= 0 || it <= durationMs * MAX_MIX_IN_SHARE)
        }

    /** Where the first sound is, when it is near the start. */
    val trustedFirstSoundMs: Long?
      get() = firstSoundMs?.takeIf { it in 0..MAX_MIX_IN_MS }
  }

  enum class Style {
    BEAT_MATCH,
    SMOOTH,
    /**
     * Two songs with a beat that would clash if laid over each other (keys apart, tempos too far):
     * the outgoing song's last beat goes into a beat-synced echo while the incoming one drops in on
     * the first beat of its bar; the repeats ring out over it. A DJ's echo out.
     */
    ECHO_OUT,
    /**
     * Straight from one to the other on the first beat of a phrase: the outgoing song stops on the
     * one (its last beat ringing a moment, filtered), the next one starts there, often on its drop.
     */
    CUT,
    /**
     * The outgoing song's last beat rolled in ever shorter loops (a beat, half, a quarter...) while
     * its bass and highs go, then the next song lands on the one.
     */
    LOOP_ROLL,
  }

  /**
   * A beat loop: the [Piece]s before song position [endMs] played again, in order, before the song
   * goes on from [endMs] (on the outgoing song the player waits meanwhile).
   */
  data class Loop(val endMs: Double, val pieces: List<Piece>) {
    data class Piece(val lenMs: Double, val repeats: Int)

    val extraMs: Double
      get() = pieces.sumOf { it.lenMs * it.repeats }
  }

  data class Plan(
    val style: Style,
    /** Outgoing position where the blend starts. */
    val triggerMs: Long,
    /** Incoming position it starts from. */
    val incomingStartMs: Long,
    /** Length of the blend in real time. */
    val overlapMs: Long,
    /** Playback speed of the incoming song during the blend (1 = its own tempo). */
    val incomingSpeed: Float = 1f,
    /** Real time over which the incoming song returns to speed 1 after the blend. */
    val restoreMs: Long = 0L,
    /** The next song's beat (ms, at its own tempo), where known: an exit's renderer moves its entry by its bars. */
    val incomingBeatMs: Double = 0.0,
    /** An echo out between tempos too far apart to sound together (see [echoOut]). */
    val apartTempos: Boolean = false,
    /** Blend progress (0..1) where the basslines swap, on a bar. */
    val bassSwapAt: Float = 0.5f,
    /** One beat as a fraction of the blend: how fast the bass swap goes. */
    val beatFraction: Float = 0.05f,
    /** Whether the blend filters the songs (high-pass sweeps, bass swap). */
    val filters: Boolean = false,
    val reason: String = "",
    /** A loop on the outgoing song inside the blend (its length counts in [overlapMs]). */
    val outLoop: Loop? = null,
    /** A loop on the next song's intro, to make it last the blend. */
    val inLoop: Loop? = null,
    /**
     * The outgoing song's level at the end of the blend (0..1): it does not vanish there but lingers
     * quietly under the next song, fading over [tailFillMs] while that one settles at its own tempo.
     */
    val tailFill: Float = 0f,
    val tailFillMs: Long = 0L,
    /** How long the next song takes to return to its own tempo after the blend; -1: the caller's. */
    val easeMs: Long = -1L,
    /** The next song builds under the outgoing phrase and drops on the cue (a DJ's EQ hand-over). */
    val dropOnCue: Boolean = false,
    /** A style the listener chose (Smart Crossmix, manual): its curves instead of the planner's. */
    val flavour: Flavour = Flavour.NONE,
    /** The club blend's curves (see clubBlend). */
    val club: Boolean = false,
    /** YumaPlayer's "underwater" curves (see underwater and underwaterMix): a sung song's exit. */
    val underwater: Boolean = false,
    /** YumaPlayer's plain fade (see fadeOut and fadeMix): two songs whose tempos are apart. */
    val fade: Boolean = false,
    /** The DJ effect over an automatic transition (see pickFx). */
    val fx: Fx = Fx.NONE,
  ) {
    /** A hand-over with curves of its own that keep the two songs apart, synced or not. */
    val ownCurves: Boolean
      get() = underwater || fade
  }

  /** DJ effects over an automatic transition, for variety. */
  enum class Fx {
    /** Just the blend (the bass swap). */
    NONE,
    /** A high-pass sweep: the outgoing song thins out (a synced blend: over its last 8 beats). */
    FILTER,
    /** The outgoing song's last beat into a beat-synced echo (exits only). */
    ECHO,
    /** The outgoing song slows to a stop like a turntable. */
    TAPE_STOP,
    /** The outgoing song's last two beats rolled (1/2, 1/4, 1/8 of a beat), into the one (exits only). */
    ROLL,
  }

  /**
   * Smart Crossmix's manual styles (the names of its settings), rendered by this engine on the
   * placement the planner found: the next song's landing point (its drop, or the one) stays where
   * the planner put it, on the outgoing phrase, and the style decides how the songs get there.
   */
  enum class Flavour {
    /** The planner's own choice (Smart Crossmix "Auto"). */
    NONE,
    /** Equal power, one bassline at a time, the voices kept apart by their mids. */
    SMOOTH_BLEND,
    /** The next song comes up with no bass; the basslines swap on its drop. */
    BASS_SWAP,
    /** The outgoing song's last beat rings out in a beat-synced echo over the next song's one. */
    ECHO_FADE,
    /** The outgoing song thins under a rising high-pass into the next song's beat. */
    FILTER_SWEEP,
    /** A two-bar build (the outgoing song thinning and lifting) into the next song's drop. */
    ENERGY_LIFT,
    /** A long, gentle hand-over: the outgoing song dulls under a low-pass, the next one rises. */
    CHILL_DROP,
    /** The outgoing song slows to a halt like a stopped turntable; the next one lands on the one. */
    TAPE_STOP,
  }

  /** Beats of a manual transition per Smart Crossmix length preset (by its name). */
  fun beatsForLength(lengthName: String?): Int =
    when (lengthName) {
      "SHORT" -> 16
      "LONG" -> 64
      else -> 32
    }

  /**
   * A manual Smart Crossmix transition: [flavour] over [lengthBeats] beats of the outgoing song.
   * Placed by the planner (the same analysis, phrases and alignment as the automatic mix): the next
   * song's landing point (its drop on a phrase boundary, or the one of an echo) becomes the style's
   * cue, the blend built around it. Two songs without a common beat keep the planner's time-based
   * placement and get the style's curves over it.
   */
  fun planStyled(
    out: Track,
    incoming: Track?,
    positionMs: Long,
    fadeMs: Long,
    flavour: Flavour,
    lengthBeats: Int,
    beatSync: Boolean = true,
    tailRoomMs: Long = 0L,
  ): Plan? {
    val auto = plan(out, incoming, positionMs, fadeMs, beatSync, tailRoomMs) ?: return null
    if (flavour == Flavour.NONE) return auto
    val beatMs = if (auto.style != Style.SMOOTH) auto.overlapMs * auto.beatFraction.toDouble() else 0.0
    if (beatMs <= 0.0 || incoming == null) {
      // No beat in common: the style over the planner's fade (its length is the user's crossfade
      // length times the preset); a "bar" there is two seconds.
      val bar = (2_000.0 / auto.overlapMs.coerceAtLeast(1)).toFloat().coerceIn(0.02f, 0.25f)
      return auto.copy(
        flavour = flavour,
        bassSwapAt = cueFor(flavour, 4f / bar).coerceIn(0.3f, 0.9f),
        beatFraction = bar / 4f,
        filters = true,
        dropOnCue = false,
        reason = "${auto.reason}; manual: $flavour",
      )
    }
    val speed = auto.incomingSpeed.toDouble()
    // The landing point: where the next song's drop meets the outgoing phrase boundary (a phrase
    // blend ends there), or the one of an echo out (its cue).
    val landFrac = if (auto.dropOnCue || auto.style == Style.BEAT_MATCH) 1.0 else auto.bassSwapAt.toDouble()
    val landOut = auto.triggerMs + auto.overlapMs * landFrac
    val landIn = auto.incomingStartMs + auto.overlapMs * landFrac * speed
    val ease = easeNeeded(auto.incomingSpeed)
    val latestEnd = out.audibleEndMs - HANDOVER_ROOM_MS - ease
    val earliest = positionMs + 1_000.0
    var beats = lengthBeats.coerceIn(8, 64)
    while (beats > 8 && beats * beatMs > MAX_LONG_BLEND_MS) beats /= 2
    var shift = 0 // phrases (32 beats) the landing moves back so the blend's tail fits
    fun fits(b: Int, s: Int): Boolean {
      val c = cueFor(flavour, b.toFloat())
      val land = landOut - s * 32 * beatMs
      val start = land - c * b * beatMs
      val inStart = landIn - s * 32 * beatMs * speed - c * b * beatMs * speed
      return start >= earliest && start + b * beatMs <= latestEnd && inStart >= 0.0
    }
    while (!fits(beats, shift)) {
      when {
        beats > 8 -> beats /= 2
        shift < 2 -> {
          shift++
          beats = lengthBeats.coerceIn(8, 64)
        }
        else -> return auto.copy(flavour = flavour, reason = "${auto.reason}; manual: $flavour on the planner's placement")
      }
    }
    val c = cueFor(flavour, beats.toFloat())
    val land = landOut - shift * 32 * beatMs
    val start = land - c * beats * beatMs
    val inStart = landIn - shift * 32 * beatMs * speed - c * beats * beatMs * speed
    return auto.copy(
      style = Style.BEAT_MATCH,
      triggerMs = start.roundToLong(),
      incomingStartMs = inStart.roundToLong().coerceAtLeast(0L),
      overlapMs = (beats * beatMs).roundToLong(),
      bassSwapAt = c,
      beatFraction = 1f / beats,
      filters = true,
      outLoop = null,
      inLoop = null,
      tailFill = 0f,
      tailFillMs = 0L,
      dropOnCue = false,
      flavour = flavour,
      reason = "manual $flavour, $beats beats, landing on the planner's cue" +
        (if (shift > 0) " a phrase earlier" else "") + " (${auto.reason})",
    )
  }

  /** Where a manual style lands the next song in a blend of [beats] beats (0..1). */
  private fun cueFor(flavour: Flavour, beats: Float): Float =
    when (flavour) {
      Flavour.SMOOTH_BLEND, Flavour.CHILL_DROP -> 0.5f
      // A bar after the landing: the outgoing song leaves (or echoes, or has stopped) within it.
      else -> (1f - 4f / beats).coerceIn(0.5f, 0.95f)
    }

  /** Length of the filtered blend between two songs with a beat that are not beat-synced. */
  const val FILTERED_BLEND_MS = 16_000L

  /** The fade of a sung song left between two of its parts (see smooth). */
  private const val SUNG_FADE_MS = 6_000.0

  /**
   * @param positionMs where the outgoing song is now: a plan never starts in the past.
   * @param fadeMs the user's crossfade length, used by the smooth style.
   * @param beatSync whether a beat-matched blend may be planned: off, two songs with a beat get a
   *   filtered blend of at least [FILTERED_BLEND_MS] on the outgoing bar grid instead.
   * @param tailRoomMs time the blend must end before the outgoing song does (the mix engine eases
   *   the next song back to its own tempo and hands it over to the player there).
   */
  fun plan(
    out: Track,
    incoming: Track?,
    positionMs: Long,
    fadeMs: Long,
    beatSync: Boolean = true,
    tailRoomMs: Long = 0L,
    /** Only this style if it can be planned (the PC bench, to hear each one). */
    force: Style? = null,
    /**
     * Whether the blend is mixed stem by stem: the next song's vocals are then held back until its
     * first line after the blend, so they need not decide where it starts.
     */
    stems: Boolean = false,
  ): Plan? {
    val placed = place(out, incoming, positionMs, fadeMs, beatSync, tailRoomMs, force, stems) ?: return null
    // A seek into the last seconds is followed by a re-plan from the new position: a plain filtered
    // fade squeezed in right where the listener landed has nothing to put the two songs in time (it
    // starts at an arbitrary point of the phrase) and is heard as out of tempo — a plain crossfade
    // is the better answer there. A beat-matched blend is placed on the bars and stays in time, so
    // it may still be shrunk to fit.
    if (placed.style == Style.SMOOTH) {
      val room = if (out.hasBeat) out.periodMs * 4 else MIN_BLEND_ROOM_MS.toDouble()
      if (placed.triggerMs - positionMs < maxOf(room, MIN_BLEND_ROOM_MS.toDouble())) return null
    }
    return placed.copy(fx = pickFx(placed, out, incoming))
  }

  private fun place(
    out: Track,
    incoming: Track?,
    positionMs: Long,
    fadeMs: Long,
    beatSync: Boolean,
    tailRoomMs: Long,
    force: Style?,
    stems: Boolean,
  ): Plan? {
    val earliest = positionMs + 1_000
    withStems = stems
    // A sung song whose verses and choruses are known is left between two of them, on the beat,
    // with an echo (what a DJ does with rap): a blend placed by the loudness alone fell in the middle
    // of a verse or a chorus.
    val echoesOut = force == null && beatSync && incoming != null && out.hasBeat && incoming.hasBeat && out.parts != null && out.sung
    fun echoPlan(): Plan? {
      if (!echoesOut) return null
      val ratio = unstretched(foldRatio(out.bpm / incoming!!.bpm))
      val speed = if (abs(ratio - 1f) <= MAX_TEMPO_CHANGE) ratio else 1f
      // Stretched to the outgoing tempo when the next song has bars before its entry to line up;
      // otherwise (it starts hot) at its own tempo, which an echo does not need.
      return (echoOut(out, incoming, speed, earliest, tailRoomMs) ?: echoOut(out, incoming, 1f, earliest, tailRoomMs))
        ?.let { it.copy(reason = "${it.reason}: a sung song left between two of its parts") }
    }
    // A sung song (not two dance tracks): YumaPlayer's underwater hand-over in its last 30 s.
    fun underwaterPlan(): Plan? =
      if (force == null && incoming != null && out.sung) underwater(out, incoming, earliest, beatSync, tailRoomMs) else null
    // Two dance tracks: blended first, sung or not; the echo only if no blend fits.
    val clubPair = incoming != null && out.dance && incoming.dance
    if (!clubPair) underwaterPlan()?.let { return it }
    if (!clubPair) echoPlan()?.let { return it }
    // Both songs' shapes known: the transition is chosen for the pair among all the styles.
    if (beatSync && incoming != null && out.hasBeat && incoming.hasBeat && (out.sections != null || force != null)) {
      choose(out, incoming, earliest, fadeMs, tailRoomMs, force)?.let { return it }
      if (force != null) return null
    }
    if (clubPair) underwaterPlan()?.let { return it }
    if (clubPair) echoPlan()?.let { return it }
    if (beatSync && incoming != null && out.hasBeat && incoming.hasBeat) {
      val ratio = unstretched(foldRatio(out.bpm / incoming.bpm))
      // Close tempos: the long blend, the two songs laid over each other.
      if (abs(ratio - 1f) <= MAX_TEMPO_CHANGE) {
        beatMatch(out, incoming, ratio, earliest, tailRoomMs)?.let { return it }
      }
      // Tempos too far apart to lay one over the other: Yuma's plain fade in the last 30 s.
      if (force == null) fadeOut(out, incoming, earliest, tailRoomMs)?.let { return it }
    }
    return smooth(out, incoming, earliest, fadeMs, beatSync, tailRoomMs)
  }

  /**
   * The transition for this pair, the way a DJ picks one: every style that can be placed is
   * placed, scored, and the best wins.
   * - A long blend (16 bars, or 32 riding a long outro) when the tempos are close and neither voice
   *   would sing over the other: the bass swapped on the phrase, highs and mids handed over by EQ.
   *   When the outgoing song's clean outro is too short for it, its last voice-free bars are looped.
   * - A loop roll into the next song's drop, for dance songs with a build before their drop.
   * - A cut on the one, at the end of the outgoing song's last full-power phrase, into the next
   *   song's drop (or first bar): for songs that start hot, voices to the end, keys that clash.
   * - An echo out: the last beat of the phrase rings out (thin, no bass) over the next song's one.
   * - The filtered fade, for tempos far apart.
   */
  private fun choose(out: Track, incoming: Track, earliest: Long, fadeMs: Long, tailRoomMs: Long, force: Style?): Plan? {
    val ratio = unstretched(foldRatio(out.bpm / incoming.bpm))
    val closeTempo = abs(ratio - 1f) <= MAX_TEMPO_CHANGE
    val keys = keysCompatible(out, incoming)
    val candidates = ArrayList<Pair<Plan, Float>>()
    fun add(plan: Plan?, score: Float, why: String) {
      if (plan != null) candidates += plan.copy(reason = "${plan.reason}: $why") to score
    }
    if (closeTempo && (force == null || force == Style.BEAT_MATCH)) {
      // Two songs with a beat and no voices in the way: the club blend, always, above the rest.
      clubBlend(out, incoming, ratio, earliest)?.let { return it.copy(reason = "${it.reason}: no voices over each other") }
    }
    if (closeTempo) {
      val blend = beatMatch(out, incoming, ratio, earliest, tailRoomMs)
      val clean = blend?.let { blendIsClean(out, incoming, it) } ?: false
      // With the song's phrases known the phrase-aligned blends below come first; this one is the
      // fallback.
      add(blend, if (clean) 2.5f + (if (keys == true) 0.5f else 0f) else 1.2f, if (clean) "no voices over each other" else "voices would meet")
      // A late breakdown is where a DJ brings the next song in (the user's favourite): the longest
      // blend, the next drop landing as it ends.
      // Phrase by phrase, as a DJ: the next song comes in at the start of a phrase of the
      // outgoing one (never inside a running drop) and drops as that phrase ends.
      add(outroBlend(out, incoming, ratio, earliest, tailRoomMs), 3.4f, "the next drop as the outro ends")
      add(breakdownBlend(out, incoming, ratio, earliest, tailRoomMs), 3.2f, "over the last breakdown, the next drop at its end")
      add(lastPhraseBlend(out, incoming, ratio, earliest, tailRoomMs), 3.1f, "the next drop as the last phrase ends")
      if (!clean) {
        // No looped blend in production: an outro loop jumps the outgoing song's audio back on itself
        // and every jump that is not sample exact is a click — it was heard as a glitchy blend, and
        // the engine's own match scored it lower than any other style. The echo out and the cut are
        // on the beat and leave the audio alone; the bench can still ask for the loop.
        if (force == Style.LOOP_ROLL) add(loopedBlend(out, incoming, ratio, earliest, tailRoomMs), 1f, "the clean outro looped to make room")
        add(echoOut(out, incoming, ratio, earliest, tailRoomMs), 2.0f, "voices to the end")
      }
      // A loop roll was the bench's showy transition, but in listening it jumps the outgoing song's
      // audio back on itself: every jump that is not sample exact is a click, and it was heard as a
      // glitchy blend. It stays off in production until the loop is click-free (the bench asks for it).
      if (force == Style.LOOP_ROLL) add(loopRoll(out, incoming, ratio, earliest, tailRoomMs), 1f, "rolled into the next song's drop")
    }
    // A clean cut on the one: for a next song that starts hot, or two keys that clash (a blend of
    // them is worse than a cut — the bench's cuts sounded right). Never inside a running phrase.
    // Cuts on the one were heard as abrupt ("transizioni secche in 2 secondi"): only on request.
    // A verse running to the end of the outgoing song (rap, a song that sings over its outro): no
    // overlap is better than two voices at once, and that is what a blend gives — the outgoing's
    // last line under the incoming's first. It is cut on the one, at the end of the last phrase.
    val outVoiceToTheEnd =
      out.lastVocalMs?.let { it >= (out.lastPowerEndMs ?: out.durationMs) - 12_000 } == true
    // A verse to the end: the long echo out leaves on the phrase's last beat (see below), not a cut.
    if (outVoiceToTheEnd && closeTempo) {
      add(echoOut(out, incoming, ratio, earliest, tailRoomMs), 2.8f, "a verse to the end: echo out on the phrase")
    }
    if (force == Style.CUT) add(
      cut(out, incoming, earliest),
      when {
        incoming.startsHot -> 2.2f
        keys == false -> 2.0f
        else -> 1.7f
      },
      when {
        incoming.startsHot -> "the next song starts hot"
        keys == false -> "keys apart"
        else -> "on the one"
      },
    )
    if (!closeTempo && force == null) fadeOut(out, incoming, earliest, tailRoomMs)?.let { return it }
    if (!closeTempo) {
      val voiceToTheEnd = out.lastVocalMs?.let { it >= (out.lastPowerEndMs ?: out.durationMs) - 12_000 } == true
      // Tempos apart: two grids laid over each other for sixteen seconds are out of phase within a
      // bar or two, and it sounds like two songs fighting. A DJ leaves on the last beat of a phrase
      // and lets the echo ring over the next song's one, which needs no common tempo at all.
      add(echoOut(out, incoming, 1f, earliest, tailRoomMs), if (voiceToTheEnd) 2.4f else 2.1f, if (voiceToTheEnd) "tempos apart, a voice to the end" else "tempos apart")
      // With a verse to the end, a cut says it better than an echo that repeats the verse.
      // (A verse to the end, tempos apart: the echo out above, its score raised by the voice.)
      // With no phrase to leave on, a short filtered swap (see smooth: its length follows the gap).
      add(smooth(out, incoming, earliest, fadeMs, true, tailRoomMs), 1.8f, "tempos apart")
    } else if (force == Style.ECHO_OUT) {
      add(echoOut(out, incoming, ratio, earliest, tailRoomMs), 1f, "asked for")
    }
    val pool = if (force != null) candidates.filter { it.first.style == force } else candidates
    return pool.maxByOrNull { it.second }?.first
  }

  /** Whether a placed blend lays no voice over the other's (the outgoing one ends by the swap). */
  private fun blendIsClean(out: Track, incoming: Track, plan: Plan): Boolean {
    val swapMs = plan.triggerMs + plan.overlapMs * plan.bassSwapAt
    val outOk = out.lastVocalMs?.let { it <= swapMs + out.periodMs } ?: true
    val inSwap = plan.incomingStartMs + plan.overlapMs * plan.bassSwapAt * plan.incomingSpeed
    // With stems the next song's vocals wait for their line: only the outgoing ones matter.
    val inOk = withStems || incoming.firstVocalMs?.let { it >= inSwap - incoming.periodMs } ?: true
    return outOk && inOk
  }

  /**
   * Where the outgoing song's last full-power phrase ends, on its bar grid: a CUT, roll or echo
   * goes there. Never past what the player still has, never before 60 % of the song.
   */
  private fun exitPoint(out: Track, earliest: Long, room: Double, chorusBack: Boolean = false): Double? {
    val bar = out.periodMs * 4
    val end = out.audibleEndMs - room
    if (chorusBack) partExit(out, earliest.toDouble(), end)?.let { return it }
    if (chorusBack) {
      // A sung song is left right after its second-to-last chorus (its loud block), not at its very
      // end: the next song takes over where a new verse would start, and the mix means something
      // instead of an echo on the song's last seconds. Only where it is late enough (half the song).
      val ends = ArrayList<Double>()
      out.sections
        ?.filter { it.kind != SongStructure.Kind.OUTRO && it.energy >= 65 }
        ?.forEach { s -> if (ends.isNotEmpty() && abs(ends.last() - s.startMs) < bar) ends[ends.lastIndex] = s.endMs.toDouble() else ends += s.endMs.toDouble() }
      ends
        .getOrNull(ends.size - 2)
        ?.let { snapNearest(it, out.tailBars, bar) }
        ?.takeIf { it <= end && it >= earliest && it >= out.durationMs * 0.5 }
        ?.let { return it }
    }
    // The end of the last chorus (its loudest part, where a DJ leaves the song — a rap verse is
    // quiet and long, and leaving inside it is a line chopped off), when the structure knows the
    // sections; otherwise where the song's last power section or its measured outro ends.
    val lastLoud = out.sections
      ?.filter { it.kind != SongStructure.Kind.OUTRO && it.energy >= 65 }
      ?.maxOfOrNull { it.endMs }
    val e =
      lastLoud?.toDouble()
        ?: out.lastPowerEndMs?.toDouble()
        ?: out.trustedMixOutMs?.toDouble()
        ?: return null
    var at = snapNearest(e, out.tailBars, bar)
    // A cut, a roll or an echo leaves on a bar: never through a sung line. The song's last line may
    // run past where its last section ends (a verse to the end), and cutting it in half is heard as
    // a line chopped off — the cut goes after it, on the bar.
    out.lastVocalMs?.toDouble()?.let { line ->
      if (at < line + out.periodMs) at = snapUp(line, out.tailBars, bar)
    }
    if (at > end) at = snapDown(end, out.tailBars, bar * 2)
    if (at < earliest || at < out.durationMs * 0.6) return null
    return at
  }

  /**
   * Where a sung song (rap above all) is left: between two of its parts, never inside a verse or a
   * chorus (the user heard exits in the middle of both: the loudness sections saw one long body).
   * The end of its second-to-last chorus (parts that repeat), else of its last one, else its last
   * change of sound; from half the song on, by [end]. Null when its parts are not known.
   */
  private fun partExit(out: Track, earliest: Double, end: Double): Double? {
    val parts = out.parts ?: return null
    // From 70 % of the song: the exits at 40-50 % were heard as the song cut in half.
    val from = maxOf(earliest, out.durationMs * 0.7)
    fun ok(t: Double) = t in from..end
    // Choruses: parts that come back closely and last 10 s at least, touching ones one block.
    val blocks = ArrayList<Double>()
    var open = false
    for (p in parts) {
      val chorus = p.repeat >= SongStructure.CHORUS_REPEAT && p.endMs - p.startMs >= 10_000
      if (chorus && open) blocks[blocks.lastIndex] = p.endMs.toDouble()
      else if (chorus) blocks += p.endMs.toDouble()
      open = chorus
    }
    val bar = out.periodMs * 4
    fun onBar(t: Double) = if (out.hasBeat) snapNearest(t, out.tailBars, bar) else t
    // The second-to-last chorus may end a little before half the song (rap: 42-49 % in the songs
    // measured): from 40 % on.
    blocks.getOrNull(blocks.size - 2)?.let(::onBar)?.takeIf(::ok)?.let { return it }
    blocks.lastOrNull()?.let(::onBar)?.takeIf(::ok)?.let { return it }
    return parts.dropLast(1).map { onBar(it.endMs.toDouble()) }.lastOrNull(::ok)
  }

  /**
   * Where the next song comes in on a cut, roll or echo: its drop, else the end of its intro (the
   * first sustained-energy downbeat the analysis found), else its first bar. The intro's end is
   * the entry point a DJ uses on a song with no drop to land on (a rap verse, a plain body), and
   * it is measured: without it a song the structure analysis could not section came in at 0 s.
   */
  private fun entryPoint(incoming: Track): Double {
    val bar = incoming.periodMs * 4
    val first = snapUp((incoming.trustedFirstSoundMs ?: 0L).toDouble(), incoming.headBars, bar)
    val target = incoming.dropMs?.toDouble() ?: incoming.trustedMixInMs?.toDouble() ?: return first
    // A drop (or intro end) more than 32 beats / 30 s in is a song that is not built for DJs (pop,
    // rap, rock): started there it comes in mid-song. It starts from its first bar instead.
    if (target - first > minOf(MAX_ENTRY_MS, 32 * incoming.periodMs)) return first
    return snapNearest(target, incoming.headBars, bar).coerceAtLeast(first)
  }

  /**
   * How long the next song takes to come back to its own tempo after a blend: none unstretched, 2 s
   * for a stretch under 1 % (about a BPM, not heard), the full release beyond.
   */
  private fun easeNeeded(speed: Float): Double =
    when {
      speed == 1f -> 0.0
      abs(speed - 1f) <= 0.01f -> 2_000.0
      else -> TAIL_FILL_MS.toDouble()
    }

  /** Room the engine needs after the transition: little when the next song is not stretched. */
  private fun roomAfter(speed: Float, tailRoomMs: Long): Double =
    (if (speed == 1f) minOf(tailRoomMs, HANDOVER_ROOM_MS) else tailRoomMs).toDouble() + END_MARGIN_MS

  private fun cut(out: Track, incoming: Track, earliest: Long): Plan? {
    val e = exitPoint(out, earliest, roomAfter(1f, HANDOVER_ROOM_MS)) ?: return null
    val beat = out.periodMs
    return Plan(
      style = Style.CUT,
      triggerMs = e.roundToLong(),
      incomingStartMs = entryPoint(incoming).roundToLong(),
      overlapMs = beat.roundToLong(),
      beatFraction = 1f,
      bassSwapAt = 0f,
      filters = true,
      reason = "cut on the one",
    )
  }

  /**
   * The outgoing song's last beat rolled (1, 1/2, 1/4, 1/8 beat loops: one bar) at the end of its
   * last full-power phrase, the next song coming up thin a bar before and landing its drop on the
   * one after the roll.
   */
  private fun loopRoll(out: Track, incoming: Track, speed: Float, earliest: Long, tailRoomMs: Long): Plan? {
    val drop = incoming.dropMs ?: return null
    val beat = out.periodMs
    val e = exitPoint(out, earliest + (4 * beat).toLong(), roomAfter(speed, tailRoomMs)) ?: return null
    val inBeat = incoming.periodMs
    val dropAt = snapNearest(drop.toDouble(), incoming.headBars, inBeat * 4)
    // A bar of lead-in, a bar of roll: the next song's last 8 beats before its drop.
    val start = dropAt - 8 * inBeat
    if (start < (incoming.trustedFirstSoundMs ?: 0L) - inBeat) return null
    val roll =
      Loop(
        e,
        listOf(Loop.Piece(beat, 2), Loop.Piece(beat / 2, 2), Loop.Piece(beat / 4, 2), Loop.Piece(beat / 8, 4)),
      )
    return Plan(
      style = Style.LOOP_ROLL,
      triggerMs = (e - 4 * beat).roundToLong(),
      incomingStartMs = start.roundToLong().coerceAtLeast(0L),
      overlapMs = (8 * beat).roundToLong(),
      incomingSpeed = speed,
      restoreMs = if (speed == 1f) 0L else (RESTORE_BEATS * beat).roundToLong(),
      bassSwapAt = 1f,
      beatFraction = 1f / 8,
      filters = true,
      reason = "loop roll",
      outLoop = roll,
    )
  }

  /**
   * A long blend whose outgoing side is the song's clean outro (after its last voice) looped:
   * its last 4 voice-free bars (or 2) played again until the blend fits.
   */
  private fun loopedBlend(out: Track, incoming: Track, speed: Float, earliest: Long, tailRoomMs: Long): Plan? {
    val lastVoice = out.lastVocalMs?.toDouble() ?: return null
    val beat = out.periodMs
    val bar = 4 * beat
    val room = roomAfter(speed, tailRoomMs)
    // Only music is looped, never a fade to silence: the loop ends by the last section with power.
    val loudEnd = out.sections?.lastOrNull { it.energy >= MIN_LOOP_ENERGY }?.endMs?.toDouble() ?: Double.MAX_VALUE
    val end = snapDown(minOf(out.audibleEndMs - room, loudEnd + 1), out.tailBars, bar)
    val cleanFrom = snapUp(lastVoice, out.tailBars, bar)
    val cleanBeats = ((end - cleanFrom) / beat).roundToLong().toInt()
    if (cleanBeats < 8 || end < out.durationMs * 0.6 || cleanFrom < earliest) return null
    val loopBeats = if (cleanBeats >= 16) 16 else 8
    val beats = 32
    // The blend from the clean part; its swap halfway: the loop makes up what the end lacks.
    val trigger = cleanFrom
    val missing = trigger + beats * beat - end
    if (missing <= 0) return null
    val repeats = ceil(missing / (loopBeats * beat)).toInt()
    if (repeats > 4) return null
    val overlap = (end - trigger) + repeats * loopBeats * beat
    val usedBeats = (overlap / beat).roundToLong().toInt()
    val inPeriod = incoming.periodMs
    val inBar = 4 * inPeriod
    val inFirstBar = snapUp((incoming.trustedFirstSoundMs ?: 0L).toDouble(), incoming.headBars, inBar)
    val target = (incoming.dropMs ?: incoming.trustedMixInMs)?.toDouble()
    var incomingStart = target?.let { (it - usedBeats * inPeriod).coerceAtLeast(inFirstBar) } ?: inFirstBar
    incoming.firstVocalMs?.toDouble()?.let { firstLine ->
      if (firstLine < incomingStart + usedBeats / 2 * inPeriod) {
        incomingStart = snapDown(firstLine - usedBeats * inPeriod, incoming.headBars, inBar).coerceAtLeast(inFirstBar)
      }
    }
    val phrase = if (usedBeats >= 32) 16 else 8
    val swapBeat = (Math.round(usedBeats / 2.0 / phrase) * phrase).toInt().coerceIn(4, maxOf(4, usedBeats - 4))
    return Plan(
      style = Style.BEAT_MATCH,
      triggerMs = trigger.roundToLong(),
      incomingStartMs = incomingStart.roundToLong().coerceAtLeast(0L),
      overlapMs = overlap.roundToLong(),
      incomingSpeed = speed,
      restoreMs = if (speed == 1f) 0L else (RESTORE_BEATS * beat).roundToLong(),
      bassSwapAt = swapBeat.toFloat() / usedBeats,
      beatFraction = 1f / usedBeats,
      filters = true,
      reason = "beat match $usedBeats beats, outro looped ${loopBeats} beats x$repeats",
      outLoop = Loop(end, listOf(Loop.Piece(loopBeats * beat, repeats))),
    )
  }

  /** Set by [plan] for the call (the planner is single-threaded per call; see [plan]'s stems). */
  /** The windows the voices are read in: the first 20 s and the last 30 s of a song. */
  private const val HEAD_WINDOW_MS = 20_000L
  private const val TAIL_WINDOW_MS = 30_000L

  @Volatile private var withStems = false

  /**
   * A stretch this small is left out: the drift over a blend is a few ms, while the stretcher's
   * splices every 20 ms smear the kicks (heard as lag).
   */
  private fun unstretched(ratio: Float): Float = if (abs(ratio - 1f) < MIN_STRETCH) 1f else ratio

  private const val MIN_STRETCH = 0.0015f

  /** Tempo ratio folded by octaves (a 70 BPM song against a 140 BPM one is a 1:1 match). */
  fun foldRatio(raw: Float): Float {
    var r = raw
    if (!r.isFinite() || r <= 0f) return 1f
    while (r > 1.4f) r /= 2f
    while (r < 0.71f) r *= 2f
    return r
  }

  /** Same key, relative major/minor, or a fifth apart (neighbours on the Camelot wheel). */
  fun keysCompatible(a: Track, b: Track): Boolean? {
    val pa = a.keyPitchClass ?: return null
    val pb = b.keyPitchClass ?: return null
    // Compare on the circle of fifths, minors folded onto their relative major.
    fun fifths(pc: Int, minor: Boolean?): Int {
      val major = if (minor == true) (pc + 3) % 12 else pc
      return (major * 7) % 12
    }
    val d = abs(fifths(pa, a.keyIsMinor) - fifths(pb, b.keyIsMinor)) % 12
    return minOf(d, 12 - d) <= 1
  }

  /**
   * How well [candidate] mixes after [out]: 0 = only a smooth crossfade, up to 2 for the same tempo
   * (a beat match), +1 for a compatible key. Null candidates (not analyzed) score nothing.
   */
  fun mixScore(out: Track, candidate: Track?): Float {
    if (candidate == null) return 0f
    var score = 0f
    if (out.hasBeat && candidate.hasBeat) {
      val off = abs(foldRatio(out.bpm / candidate.bpm) - 1f)
      // A tempo match is only worth what the two grids are worth (a shaky grid drifts in a blend),
      // and it falls fast with the stretch: a compatible key at 5.9 % apart beat three songs at
      // under 1 %, and that pair could not be beat-matched on the phone.
      val sure = minOf(out.confidence, candidate.confidence).coerceIn(0.8f, 1f)
      if (off <= SYNC_TEMPO_CHANGE) score += 3f * (1f - off / SYNC_TEMPO_CHANGE) * sure
    }
    if (keysCompatible(out, candidate) == true) score += 1f
    // The energy carries on (DJ mix studies: sets ride an energy line, a sudden fall empties the
    // floor): the next song's first drop against the outgoing song's last full-power section.
    val outEnergy = out.sections?.lastOrNull { it.kind == SongStructure.Kind.BODY || it.kind == SongStructure.Kind.DROP }?.energy
    val inEnergy = candidate.sections?.firstOrNull { it.kind == SongStructure.Kind.DROP || it.kind == SongStructure.Kind.BODY }?.energy
    if (outEnergy != null && inEnergy != null) {
      val fall = outEnergy - inEnergy
      if (fall > 25) score -= 0.5f else if (abs(fall) <= 10) score += 0.25f
    }
    // The style carries on (auto-DJ systems weigh it most: djMixer's style 0.5 against key 0.3 and
    // tempo 0.2): a club track into a club track, not into a slow sung one in the middle of a set.
    if (out.sections != null && candidate.sections != null) {
      score += if (out.dance == candidate.dance) 0.5f else -0.5f
    }
    // Two voices at once is the clash listeners hear first: a verse running to the outgoing song's
    // end into a song that sings from its first seconds.
    val outSingsToTheEnd = out.lastVocalMs?.let { it >= out.durationMs - 15_000 } == true
    val inSingsAtOnce = candidate.firstVocalMs?.let { it <= 8_000 } == true
    if (outSingsToTheEnd && inSingsAtOnce) score -= 0.5f
    return score
  }

  /**
   * Among the next few songs ([candidates], the first being the one that would play next), the one
   * to move up so it plays next: when it mixes better than that one. A compatible key over a closer
   * tempo (or the other way round) is enough: both are the difference between a mix that lands and
   * one that fights, and the queue is the place to fix it. Null keeps the order.
   */
  fun pickBestNext(out: Track, candidates: List<Track?>): Int? {
    if (candidates.size < 2) return null
    // What the engine can actually do comes first (a beat-matched transition the planner places
    // and the renderer can lock), then how well it fits (tempo, key, energy).
    val tiers = candidates.map { mixTier(out, it) }
    val scores = candidates.map { mixScore(out, it) }
    val best = candidates.indices.maxWithOrNull(compareBy<Int>({ tiers[it] }, { scores[it] })) ?: return null
    if (best == 0) return null
    return if (tiers[best] > tiers[0] || scores[best] >= scores[0] + CLEARLY_BETTER) best else null
  }

  /** Tempos apart the renderer still beat-matches (its stretch limit, BlendRenderer.MAX_STRETCH). */
  const val SYNC_TEMPO_CHANGE = 0.06f

  /**
   * What the engine can do with [candidate] after [out]: 2, a beat-matched transition the planner
   * places (a blend, or a sung song's exit on the beat) within the renderer's stretch; 1, tempos
   * that close but nothing placed; 0, neither (a fade or an echo at its own tempo at best).
   */
  fun mixTier(out: Track, candidate: Track?): Int {
    if (candidate == null || !out.hasBeat || !candidate.hasBeat) return 0
    if (abs(foldRatio(out.bpm / candidate.bpm) - 1f) > SYNC_TEMPO_CHANGE) return 0
    val p = runCatching { plan(out, candidate, positionMs = 0L, fadeMs = 8_000L, tailRoomMs = 7_000L) }.getOrNull()
    return if (p != null && (p.style == Style.BEAT_MATCH || p.style == Style.ECHO_OUT)) 2 else 1
  }

  /** How much better a candidate must mix to be worth moving up: a key, or a closer tempo. */
  private const val CLEARLY_BETTER = 0.75f

  private fun beatMatch(
    out: Track,
    incoming: Track,
    speed: Float,
    earliest: Long,
    tailRoomMs: Long = 0L,
  ): Plan? {
    val outPeriod = out.periodMs
    val outBar = outPeriod * 4
    val inPeriod = incoming.periodMs
    val inBar = inPeriod * 4
    val audibleEnd = out.audibleEndMs
    val hardEnd = (out.durationMs - END_MARGIN_MS - tailRoomMs).toDouble()

    val inFirstBar = snapUp((incoming.trustedFirstSoundMs ?: 0L).toDouble(), incoming.headBars, inBar)

    // 8 bars when the tempo allows, 4 when the keys clash (two harmonies at once).
    var beats = if (32 * outPeriod <= MAX_BLEND_MS) 32 else 16
    // Keys that clash keep the long blend: the incoming song stays thin (no bass, filtered) until
    // the swap, so the harmonies barely meet, and a short blend sounded rushed.
    while (beats > MIN_BLEND_BEATS && beats * outPeriod > MAX_BLEND_MS) beats -= 4

    // The long blend the bench's previews ran: 16 bars when the song can carry them, else 12. It
    // starts where the measured outro (or the OUTRO section) starts — a DJ rides that out — or,
    // when neither is known, as far back from the end as the song allows, never from before its
    // last 40 %. Two things still veto it: the incoming song must have at least half the blend
    // before its first line (or its voice would come over the outgoing one) and the whole blend must
    // end before the stream does.
    val outroStart =
      out.trustedMixOutMs
        ?: out.sections?.lastOrNull { it.kind == SongStructure.Kind.OUTRO }?.startMs
    fun longBlendFits(b: Int, from: Double): Boolean {
      if (b * outPeriod > MAX_LONG_BLEND_MS) return false
      if (from + b * outPeriod > hardEnd) return false
      if (from < out.durationMs * 0.6) return false
      // Sixteen bars is the exception (a long techno outro, solid grids): eight bars is the DJ
      // standard the reference systems fix the transition region at, and it drifts and muddles less.
      if (b > 32 && minOf(out.confidence, incoming.confidence) < 0.95f) return false
      val firstLine = incoming.firstVocalMs ?: return true
      // Its first line must come after it has taken over: the swap is at half the blend at the
      // earliest, so there must be half the blend plus a bar before that line.
      return firstLine >= (b / 2 + 4) * incoming.periodMs
    }
    if (outroStart != null) {
      val fromOutro = snapNearest(outroStart.toDouble(), out.tailBars, outBar)
      beats = listOf(64, 48).firstOrNull { b -> b > beats && longBlendFits(b, fromOutro) } ?: beats
    }
    if (beats == 32 || outroStart == null) {
      // No outro that can hold them (or none at all): as far back from the end as the song allows.
      for (b in listOf(64, 48)) {
        if (b <= beats) continue
        val from = snapDown(minOf(out.audibleEndMs, hardEnd) - b * outPeriod, out.tailBars, outBar)
        if (longBlendFits(b, from) && from >= earliest) {
          beats = b
          break
        }
      }
    }
    // The outgoing song's drop into its outro must be heard at full power: when the blend that would
    // be long does not fit from that drop to the stream's end, the blend is shortened, not started
    // before the drop. Started early, the swap takes its bass and drums out exactly as the drop lands
    // ("it was about to drop and it switched to the next song's intro").
    out.trustedMixOutMs?.toDouble()?.let { mo ->
      if (mo + beats * outPeriod > hardEnd) {
        while (beats > MIN_BLEND_BEATS && mo + beats * outPeriod > hardEnd) beats -= 4
        // An outro too short to hold eight bars: the blend left there is a snatch — a few seconds of
        // the next song's intro over the outgoing song's last bars, heard as "a very fast transition".
        // It keeps eight bars and ends where the stream still carries it (the trigger below falls
        // back to "as late as a whole blend fits"). It used to give up here for the echo out or the
        // cut, but those no longer play for a clean pair: two solid beats ended in a plain fade
        // ("smooth: no room left for a beat-matched blend").
        if (beats < 4 * 8) beats = 4 * 8
      }
    }
    // A blend holds the two tempos against each other for its whole length, and a grid measured with
    // less confidence has a less exact tempo: the two drift apart by the end ("aligned at the start,
    // completely off at the end"). Its length follows the worse of the two confidences, and a beat
    // too uncertain for a blend is not blended at all — the echo out and the cut are on the beat and
    // need no common tempo, so they say it better than a six-second snatch.
    // The rendered blend measures both songs' beats on the decoded audio, corrects the drift and
    // checks the lock (a long fade when it cannot): a grid of 0.62 on steady 4/4 techno left a pair
    // 0.7 % apart to a plain fade. Only a grid this shaky is not blended.
    val beatConfidence = minOf(out.confidence, incoming.confidence)
    if (beatConfidence < 0.5f) return null
    if (beatConfidence < 0.9f) beats = minOf(beats, 32)
    // Start on the outro if there is one, else as late as a whole blend still fits; never
    // before the song's last minute.
    var trigger =
      out.trustedMixOutMs
        ?.toDouble()
        ?.takeIf { it + beats * outPeriod <= hardEnd }
        ?.let { snapNearest(it, out.tailBars, outBar) }
        ?: snapDown(minOf(audibleEnd, hardEnd) - beats * outPeriod, out.tailBars, outBar)
    // Never before the song's last minute (or quarter), unless a whole 8-bar blend only fits a
    // little earlier: a short blend sounds rushed. Never before 60 % of the song either.
    val wholeBlendFrom = snapDown(hardEnd - beats * outPeriod, out.tailBars, outBar)
    val floor =
      maxOf(earliest.toDouble(), minOf(out.earliestMixOutMs, maxOf(wholeBlendFrom, out.durationMs * 0.6)))
    if (trigger < floor) trigger = snapUp(floor, out.tailBars, outBar)
    // Late (a seek near the end): shrink the blend by whole bars to what is left.
    while (beats > MIN_BLEND_BEATS && trigger + beats * outPeriod > hardEnd) beats -= 4
    if (trigger + beats * outPeriod > hardEnd) return null

    // Two voices never over each other, and no voice faded mid-line: the outgoing song fades
    // after the swap, so its last line should end by then; later if the outro leaves room.
    out.lastVocalMs?.toDouble()?.let { lastLine ->
      if (lastLine > trigger + beats / 2 * outPeriod) {
        // Later, as far as the end allows; a 16-bar blend gives way to 8 bars sooner than to a
        // voice faded mid-line.
        val options = listOf(beats, 32, 24, 16).filter { it <= beats }.distinct()
        for ((i, b) in options.withIndex()) {
          val latest = snapDown(hardEnd - b * outPeriod, out.tailBars, outBar)
          val want = snapUp(lastLine - b / 2 * outPeriod, out.tailBars, outBar)
          if (want <= latest) {
            beats = b
            trigger = maxOf(trigger, want)
            break
          }
          if (i == options.lastIndex) {
            beats = b
            trigger = maxOf(trigger, latest)
          }
        }
      }
    }
    // The cue (after automix-engine, LGPL-2.1): the beat where the next song takes over, its drop
    // there: the first beat after the outgoing song's last line, between half and 7/8 of the blend.
    val cueBeat =
      (out.lastVocalMs?.let { ceil((it - trigger) / outPeriod).toInt() } ?: (beats / 2))
        .coerceIn(beats / 2, beats * 7 / 8)
        .let { (it + 3) / 4 * 4 }
        .coerceAtMost(beats * 7 / 8)
    val swapBeatGuess = cueBeat

    val overlapMs = beats * outPeriod
    // The next song's drop lands on the cue: its build plays under the outgoing song before it.
    var incomingStart =
      (incoming.dropMs ?: incoming.trustedMixInMs)?.let { (it - cueBeat * inPeriod).coerceAtLeast(inFirstBar) }
        ?.coerceAtMost(MAX_MIX_IN_MS.toDouble()) ?: inFirstBar
    // Its first voice only once it has taken over (after the swap), at best after the blend
    // (with stems its vocals wait for their line anyway).
    incoming.firstVocalMs?.toDouble()?.takeIf { !withStems }?.let { firstLine ->
      if (firstLine < incomingStart + swapBeatGuess * inPeriod) {
        incomingStart = snapDown(firstLine - beats * inPeriod, incoming.headBars, inBar).coerceAtLeast(inFirstBar)
      }
    }

    return Plan(
      style = Style.BEAT_MATCH,
      triggerMs = trigger.roundToLong(),
      incomingStartMs = incomingStart.roundToLong().coerceAtLeast(0L),
      overlapMs = overlapMs.roundToLong(),
      incomingSpeed = speed,
      restoreMs = if (speed == 1f) 0L else (RESTORE_BEATS * outPeriod).roundToLong(),
      bassSwapAt = cueBeat.toFloat() / beats,
      beatFraction = 1f / beats,
      filters = true,
      reason = "beat match ${beats} beats, the next song in on beat $cueBeat",
      tailFill = tailFill(speed),
      tailFillMs = TAIL_FILL_MS,
    )
  }

  /**
   * A long echo out (8 bars): the next song comes up thin under the outgoing song's last phrase
   * while that one thins out (high-pass rising, bass gone); its last beat goes into a beat-synced
   * echo, and on the next one the next song opens up, bass and all, the repeats ringing over it.
   * Beat-matched when the tempos are close.
   */
  private fun echoOut(out: Track, incoming: Track, speed: Float, earliest: Long, tailRoomMs: Long): Plan? {
    val period = out.periodMs
    val inBeat = if (speed == 1f) period else incoming.periodMs
    // The next song's entry point (its drop, else the end of its intro) lands on the one after
    // the echoed beat. The lead-in is as many whole bars as the next song actually has before
    // that point: a 28-beat lead on a slow song (a beat is ~900 ms) or on a short intro was
    // longer than the song, so it started at 0 s and its entry fell a few bars past the one. A
    // song that starts hot has no intro: it keeps the full echo, which is the outgoing's.
    val entry = entryPoint(incoming)
    val bar = incoming.periodMs * 4
    val firstBar = snapUp((incoming.trustedFirstSoundMs ?: 0L).toDouble(), incoming.headBars, bar)
    val room = entry - firstBar
    // A sung outgoing song: left after its second-to-last chorus, and the next song under it only
    // for that chorus's last bar (never under the chorus itself).
    val sung = out.sung
    // Two bars of the next song under it when its intro has no voice before its entry (its beat
    // only, under the outgoing chorus's last bars); one bar when it sings straight away.
    val inVoiceLate = incoming.firstVocalMs?.let { it >= entry - 500 } ?: false
    val maxLead = if (sung) (if (inVoiceLate) 8 else 4) else ECHO_LEAD_BEATS
    val leadBeats =
      if (room < inBeat) {
        maxLead
      } else {
        minOf(maxLead, (floor(room / inBeat / 4) * 4).toInt()).coerceAtLeast(4)
      }
    val echoBeats = leadBeats + (ECHO_BEATS - ECHO_LEAD_BEATS)
    val e =
      exitPoint(
        out,
        earliest + (leadBeats * period).toLong(),
        roomAfter(speed, tailRoomMs) + (echoBeats - leadBeats) * period,
        // A dance track is not left halfway: its second-to-last chorus was Keloke's 80th second of
        // 182, half the song gone ("fa schifo").
        chorusBack = sung && !out.dance,
      ) ?: return null
    // A song that starts hot has no bars before its entry: at tempos apart (nothing to line up)
    // it just starts at its beginning.
    val start = entry - leadBeats * inBeat
    if (start < 0 && speed != 1f) return null
    return Plan(
      style = Style.ECHO_OUT,
      triggerMs = (e - leadBeats * period).roundToLong(),
      incomingStartMs = start.roundToLong().coerceAtLeast(0L),
      overlapMs = (echoBeats * period).roundToLong(),
      incomingSpeed = speed,
      restoreMs = if (speed == 1f) 0L else (RESTORE_BEATS * period).roundToLong(),
      incomingBeatMs = incoming.periodMs,
      // A four-on-the-floor kick against another tempo is a train wreck: the two never overlap.
      apartTempos = (out.dance || incoming.dance) && speed == 1f && abs(incoming.periodMs / period - 1) > 0.06,
      bassSwapAt = leadBeats.toFloat() / echoBeats,
      beatFraction = 1f / echoBeats,
      filters = true,
      reason = "echo out ${leadBeats}/${echoBeats} beats",
    )
  }

  /**
   * A DJ's breakdown mix: the next song comes in over the outgoing song's last breakdown (its bass
   * gone already), long, and its drop lands as the breakdown ends; the outgoing song's last drop is
   * left out.
   */
  private fun breakdownBlend(out: Track, incoming: Track, speed: Float, earliest: Long, tailRoomMs: Long): Plan? {
    val bd = out.sections?.lastOrNull { it.kind == SongStructure.Kind.BREAKDOWN } ?: return null
    if (bd.startMs < out.durationMs * LATE_BREAKDOWN_SHARE || bd.startMs < earliest) return null
    // Only a long one (the user liked 31 s, not 15 s: too short to carry the next song's build).
    return buildIntoDrop(out, incoming, speed, bd.startMs.toDouble(), bd.endMs.toDouble(), tailRoomMs, MIN_BREAKDOWN_BLEND_MS, "in the breakdown", alignEnd = true)
  }

  /**
   * Over the outgoing song's outro, from its first bar: the next song builds under it, its drop
   * landing as the outro's phrases end.
   */
  private fun outroBlend(out: Track, incoming: Track, speed: Float, earliest: Long, tailRoomMs: Long): Plan? {
    val o = out.sections?.lastOrNull()?.takeIf { it.kind == SongStructure.Kind.OUTRO } ?: return null
    if (o.startMs < out.durationMs * 0.6 || o.startMs < earliest) return null
    return buildIntoDrop(out, incoming, speed, o.startMs.toDouble(), out.durationMs.toDouble(), tailRoomMs, 0.0, "over the outro")
  }

  /**
   * A song that ends at full power (no outro to speak of): from the first bar of its last whole
   * phrase, never in the middle of one, the next song's drop as that phrase ends.
   */
  private fun lastPhraseBlend(out: Track, incoming: Track, speed: Float, earliest: Long, tailRoomMs: Long): Plan? {
    val sections = out.sections ?: return null
    val phrase = 32 * out.periodMs
    val limit = out.audibleEndMs - HANDOVER_ROOM_MS - easeNeeded(speed)
    // The phrase starts: every section's start and every 8 bars inside it; not a drop's first
    // phrase (the next song would come in over the drop).
    val starts = ArrayList<Pair<Double, SongStructure.Kind>>()
    for (sec in sections) {
      var t = sec.startMs.toDouble()
      while (t < sec.endMs - 1) {
        // A breakdown phrase must lie inside the breakdown (not run into the drop after it).
        val inside = sec.kind != SongStructure.Kind.BREAKDOWN || t + phrase <= sec.endMs + out.periodMs * 2
        if (inside && !(sec.kind == SongStructure.Kind.DROP && t == sec.startMs.toDouble())) starts += t to sec.kind
        t += phrase
      }
    }
    // Never leaving before 60 % of the song. Nor a phrase the outgoing song drops inside: its bass
    // went (a short break), came back with its drop, and only then the next song took over — bass
    // out, bass in, then a song with less of it. The blend ends where that drop would come instead.
    val dropsInside = { t: Double ->
      sections.any { it.kind == SongStructure.Kind.DROP && it.startMs > t + 2 * out.periodMs && it.startMs < t + phrase - 2 * out.periodMs }
    }
    val fit = starts.filter { (t, _) -> t + phrase <= limit && t >= earliest && t >= out.durationMs * 0.6 && !dropsInside(t) }
    // A phrase of a late breakdown first (the next drop in place of the outgoing one), then the
    // last phrase the song has.
    val from =
      (fit.filter { it.second == SongStructure.Kind.BREAKDOWN }.maxOfOrNull { it.first }
        ?: fit.maxOfOrNull { it.first })
        ?: return null
    return buildIntoDrop(out, incoming, speed, from, from + phrase, tailRoomMs, 0.0, "on the last phrase")
  }

  /**
   * The club blend, placed the way ClubCraft (MIT/Apache-2.0, cues.rs and planner.rs) places a
   * mix-out, with pulsegrid's rule that a drop is never cut before it has played out:
   * - Beat 0 is the first downbeat with music; the blend starts on a 16-beat line.
   * - An outro of 8 to 64 bars: the blend starts with it.
   * - Otherwise one of the 16-beat lines of the last 160 beats of music where the outgoing song is
   *   not within 32 beats of a drop start, and none of its own drops starts during the blend (or
   *   within 8 beats of its end): a build-up is not cut short, a drop is heard out.
   * - Length: 32 beats, halved (to 8) until it fits before the hand-over room and before the next
   *   song's first drop; the longest that fits wins, then the latest.
   * Before, the blend was 64 beats placed on a phrase start inside the full-power part right after
   * a drop: on the bench 3 of 16 blends started within 32 beats of a drop and one ran over the
   * song's own next drop ("cambia subito dopo un drop"); with this rule none do.
   */
  private fun clubBlend(out: Track, incoming: Track, speed: Float, earliest: Long): Plan? {
    val p = out.periodMs
    val limitMs = minOf(out.audibleEndMs - HANDOVER_ROOM_MS - easeNeeded(speed), out.durationMs - CLUB_END_ROOM_MS)
    val first = (out.trustedFirstSoundMs ?: 0L).toDouble()
    var anchor = out.headBars
    while (anchor < first - p) anchor += 4 * p
    while (anchor - 4 * p >= first - p) anchor -= 4 * p
    fun beat(t: Double) = (t - anchor) / p
    fun time(b: Double) = anchor + b * p
    val musicEnd = beat(out.audibleEndMs)
    val endLine = Math.round(musicEnd / 16.0) * 16.0
    val limit = beat(limitMs)
    val drops = out.sections?.filter { it.kind == SongStructure.Kind.DROP }?.map { beat(it.startMs.toDouble()) }.orEmpty()
    fun resolved(b: Double, len: Double) =
      drops.none { (b - it) in 0.0..31.9 } && drops.none { it > b && it <= b + len + 8 }
    val inFirstBar = snapUp((incoming.trustedFirstSoundMs ?: 0L).toDouble(), incoming.headBars, incoming.periodMs * 4)
    val firstPeak = incoming.sections?.firstOrNull { it.kind == SongStructure.Kind.DROP && it.startMs > inFirstBar + 1_000 }
      ?.startMs?.toDouble() ?: incoming.durationMs.toDouble()
    val inStart = clubMixIn(incoming, inFirstBar, firstPeak)
    // Room in the next song before its first drop: the blend should not run into it.
    val roomIn = maxOf((firstPeak - inStart) / incoming.periodMs, 16.0)
    fun length(b: Double, guard: Boolean): Double? =
      listOf(32.0, 16.0, 8.0).firstOrNull { len ->
        b + len <= limit - 1 && len <= roomIn + 0.5 && time(b) >= earliest && (!guard || resolved(b, len))
      }
    val outro = out.sections?.firstOrNull { it.kind == SongStructure.Kind.OUTRO && it.startMs > out.durationMs * 0.5 }
    val atOutro = outro?.let { o ->
      val ob = Math.round(beat(o.startMs.toDouble()) / 4.0) * 4.0
      val l16 = Math.round(ob / 16.0) * 16.0
      val b = if (abs(l16 - ob) <= 4) l16 else ob
      if ((musicEnd - ob) / 4 in 8.0..64.0) length(b, guard = false)?.let { b to it } else null
    }
    val (startBeat, beats) =
      atOutro
        ?: generateSequence(Math.floor(minOf(limit - 8, endLine) / 16) * 16) { it - 16 }
          .takeWhile { it >= endLine - 160 }
          .mapNotNull { b -> length(b, guard = true)?.let { b to it } }
          .maxWithOrNull(compareBy<Pair<Double, Double>> { it.second }.thenBy { it.first })
        ?: return null
    val trigger = time(startBeat)
    val blend = beats * p
    val swapOut = trigger + blend / 2
    // One voice at a time: the outgoing song's last line before the swap, the next one's first after it.
    // No line in the analysed end reads as a last line at the window's start: no voice there at all.
    // The voice is looked for over the last 90 s: all of where the blend can start.
    val outLine = out.lastVocalMs?.takeIf { it > out.durationMs - BeatAnalyzer.VOICE_TAIL_MS + 1_000 }
    // Two voices over each other only if both sing in the blend: a voice on one side over the other's
    // instrumental is just a song with a vocal.
    val outSings = outLine?.let { it > trigger + p } == true
    val inSings = !withStems && incoming.firstVocalMs?.let { it < inStart + beats * incoming.periodMs } == true
    if (outSings && inSings) return null
    if (outLine?.let { it > swapOut + p } == true) return null
    return Plan(
      style = Style.BEAT_MATCH,
      triggerMs = trigger.roundToLong(),
      incomingStartMs = inStart.roundToLong().coerceAtLeast(0L),
      overlapMs = blend.roundToLong(),
      incomingSpeed = speed,
      restoreMs = if (speed == 1f) 0L else (RESTORE_BEATS * p).roundToLong(),
      bassSwapAt = 0.5f,
      beatFraction = (1.0 / beats).toFloat(),
      filters = true,
      club = true,
      reason = "club blend ${beats.toInt()} beats " + (if (atOutro != null) "on the outro" else "after the drop has played out") +
        if (inStart > inFirstBar + 1) ", from the next song's drums (${(inStart / 1000).roundToLong()} s)" else ", from the next song's first bar",
    )
  }

  /**
   * Where the club blend starts the next song, as ClubCraft (MIT/Apache-2.0, cues.rs) places its
   * mix-in: the 8-bar line (counted from its first bar with sound) where its drums are established
   * (drums coming in up to 2 bars after a line count from that line), at least 32 beats before
   * its first drop and its first voice, so the blend plays over intro material and the drop
   * comes after it. Its first bar when the drums are not known, or the line would be past 40 %
   * of the song.
   */
  /**
   * A sung song's exit, as YumaPlayer (GPL-3.0, CrossmixPlanner exitScore) places it: the whole
   * hand-over within the last 30 s of its music, leaving at most 12 s of it unplayed, on the bar
   * scored best:
   * - the hand-over (the middle, where the basses swap) on a phrase line: 8 bars 0.9, 4 bars 0.54,
   *   2 bars 0.22 (bars counted from the section start before it);
   * - the music dropping away there (an outro starting): + 0.6 x the energy drop;
   * - each second of music left unplayed past 4 s: - 0.06;
   * - the last line still being sung there: - 0.35; it just ended (within 2.5 s): + 0.15;
   * - the outgoing voice still on once the next song is up, while that one sings: - 0.5.
   * A change between two parts (verse, chorus) counts as an 8-bar line. It ends the player's
   * hand-over room before the music does.
   * The longest of 16, 12, 8 beats within 16 s (8.5 s not beat-matched), or 8 s without a beat; the
   * next song from its first bar,
   * at the outgoing tempo when the two are close (beat-matched), else at its own.
   * Curves: [underwaterMix]. Null when nothing fits.
   */
  private fun underwater(out: Track, incoming: Track, earliest: Long, beatSync: Boolean, tailRoomMs: Long): Plan? {
    val matched = beatSync && out.hasBeat && incoming.hasBeat
    val ratio = if (matched) unstretched(foldRatio(out.bpm / incoming.bpm)) else 1f
    val locked = matched && abs(ratio - 1f) <= MAX_TEMPO_CHANGE
    val p = out.periodMs
    val bar = 4 * p
    // The longest whole bars that fit: 16 s beat-matched, 8.5 s not (as Yuma keeps an unmatched
    // overlap, two beats apart).
    val cap = if (locked) UNDERWATER_MAX_MS else UNDERWATER_UNMATCHED_MS
    val beats = if (out.hasBeat) (listOf(16, 12, 8).firstOrNull { it * p <= cap } ?: 8) else 0
    val len = if (beats > 0) beats * p else UNDERWATER_PLAIN_MS
    val end = out.audibleEndMs
    // The player takes over after the blend: it ends that much before the music does.
    val limit = end - roomAfter(if (locked) ratio else 1f, tailRoomMs)
    val from = maxOf(earliest.toDouble(), end - UNDERWATER_WINDOW_MS)
    val starts =
      if (out.hasBeat) generateSequence(snapUp(from, out.tailBars, bar)) { it + bar }.takeWhile { it + len <= limit }.toList()
      else generateSequence(from) { it + 1_000.0 }.takeWhile { it + len <= limit }.toList()
    val sections = out.sections.orEmpty()
    val lastLine = out.lastVocalMs?.takeIf { it > out.durationMs - BeatAnalyzer.VOICE_TAIL_MS + 1_000 }?.toDouble()
    fun energyAt(t: Double) = sections.firstOrNull { t >= it.startMs && t < it.endMs }?.energy?.div(100.0)
    // A change between two parts (a verse ending, a chorus starting) counts as a phrase line: the
    // user heard exits in the middle of verses.
    val partEnds = out.parts?.dropLast(1)?.map { it.endMs.toDouble() }.orEmpty()
    fun phrase(swap: Double): Double {
      if (partEnds.any { abs(it - swap) <= bar / 3 }) return 1.0
      if (!out.hasBeat) return 0.0
      val lineStart = sections.lastOrNull { it.startMs <= swap + bar / 3 }?.startMs?.toDouble() ?: out.tailBars
      val k = Math.round((swap - lineStart) / bar).toInt()
      return when {
        abs(swap - (lineStart + k * bar)) > bar / 3 -> 0.0
        k % 8 == 0 -> 1.0
        k % 4 == 0 -> 0.6
        k % 2 == 0 -> 0.25
        else -> 0.0
      }
    }
    val inFirstBar =
      if (incoming.hasBeat) snapUp((incoming.trustedFirstSoundMs ?: 0L).toDouble(), incoming.headBars, incoming.periodMs * 4)
      else (incoming.trustedFirstSoundMs ?: 0L).toDouble()
    // The next song's first line, where one was heard, within what the blend plays of it.
    val inSings = incoming.firstVocalMs?.let { it < BeatAnalyzer.VOICE_HEAD_MS - 1_000 && it < inFirstBar + len } == true
    fun score(start: Double): Double? {
      val skipped = (end - (start + len)) / 1000
      if (skipped > 12) return null
      val swap = start + len / 2
      val drop = ((energyAt(swap - 3_000) ?: 0.0) - (energyAt(swap + 3_000) ?: 0.0)).coerceIn(-0.3, 0.5)
      val lyric = lastLine?.let { line -> if (swap < line - 200) -0.35 else if (swap - line in 0.0..2_500.0) 0.15 else 0.0 } ?: 0.0
      // Two voices at once (Yuma's vocal clash): the outgoing one still singing once the next song
      // is up (from 30 %) while that one sings within the blend.
      val clash = if (inSings && lastLine != null && lastLine > start + 0.3 * len) -0.5 else 0.0
      return phrase(swap) * 0.9 - maxOf(0.0, skipped - 4) * 0.06 + drop * 0.6 + lyric + clash
    }
    val (start, _) = starts.mapNotNull { t -> score(t)?.let { t to it } }.maxByOrNull { it.second } ?: return null
    val speed = if (locked) ratio else 1f
    return Plan(
      style = if (locked) Style.BEAT_MATCH else Style.SMOOTH,
      triggerMs = start.roundToLong(),
      incomingStartMs = inFirstBar.roundToLong().coerceAtLeast(0L),
      overlapMs = len.roundToLong(),
      incomingSpeed = speed,
      restoreMs = if (speed == 1f) 0L else (RESTORE_BEATS * p).roundToLong(),
      bassSwapAt = 0.5f,
      beatFraction = if (beats > 0) 1f / beats else 0.05f,
      filters = true,
      underwater = true,
      reason = "underwater hand-over ${if (beats > 0) "$beats beats" else "%.0f s".format(len / 1000)} in the last 30 s" +
        if (locked) ", beat-matched" else ", at its own tempo",
    )
  }

  /**
   * YumaPlayer's (GPL-3.0, MusicServiceCrossfadeMath: Copyright (C) 2026 MuwMix) underwater
   * hand-over, the shape of its code:
   * - the outgoing song dives under a low-pass: open to 5 %, down to 2.2 kHz by 35 %, held there
   *   to 45 %, then down to 1 kHz at the end (smoothstep between);
   * - its level: 1 until 45 %, then a smoothstep to 0; the next song's: 0 until 30 %, then a
   *   smoothstep to 1; the outgoing one capped by what the next one has taken (their sum <= 1);
   * - the basses swap between 45 % and 55 %: the next song's bass to 0.55 at the middle, then to
   *   1, the outgoing one's the rest; each no lower than -24 dB.
   */
  fun underwaterMix(p: Float): Mix {
    fun ss(t: Float): Float = t.coerceIn(0f, 1f).let { it * it * (3 - 2 * it) }
    val lpHz =
      when {
        p <= 0.05f -> 20_000.0
        p <= 0.35f -> 20_000.0 + (2_200.0 - 20_000.0) * ss((p - 0.05f) / 0.30f)
        p <= 0.45f -> 2_200.0
        else -> 2_200.0 + (1_000.0 - 2_200.0) * ss((p - 0.45f) / 0.55f)
      }
    // The strip's low-pass runs 20 kHz (0) to 700 Hz (1), even in log frequency.
    val lowPass = (ln(lpHz / 20_000.0) / ln(700.0 / 20_000.0)).toFloat().coerceIn(0f, 1f)
    val phase = ((p - 0.45f) / 0.10f).coerceIn(0f, 1f)
    val inBass = if (phase <= 0.5f) phase / 0.5f * 0.55f else 0.55f + (phase - 0.5f) / 0.5f * 0.45f
    // A bass level as the strip's cut: 0 open, 1 at its -26 dB shelf; -24 dB at most.
    fun cut(linear: Float): Float = (-20 * log10(linear.coerceAtLeast(0.0631f).toDouble()) / 26.0).toFloat().coerceIn(0f, 24f / 26f)
    val inGain = if (p < 0.30f) 0f else ss((p - 0.30f) / 0.70f)
    val outStage = if (p <= 0.45f) 1f else 1f - ss((p - 0.45f) / 0.55f)
    return Mix(
      outGain = minOf(outStage, 1f - inGain),
      inGain = inGain,
      outLowPass = lowPass,
      outBassCut = cut(1f - inBass),
      inBassCut = cut(inBass),
    )
  }

  /**
   * Two songs whose tempos are too far apart to lay one over the other, as YumaPlayer (GPL-3.0,
   * CrossmixPlanner.smoothFade, Copyright (C) 2026 MuwMix) hands them over: a 9 s fade in the last
   * 30 s of the music, starting as the last line ends when that fits, else as late as it can (the
   * player's hand-over room kept), on a bar; the next song from its first sound. Curves: [fadeMix].
   */
  private fun fadeOut(out: Track, incoming: Track, earliest: Long, tailRoomMs: Long): Plan? {
    val end = out.audibleEndMs
    val latest = end - roomAfter(1f, tailRoomMs) - FADE_MS
    val first = maxOf(earliest.toDouble(), end - UNDERWATER_WINDOW_MS)
    if (latest < first) return null
    val lastLine = out.lastVocalMs?.takeIf { it > out.durationMs - BeatAnalyzer.VOICE_TAIL_MS + 1_000 }?.toDouble()
    var start = lastLine?.takeIf { it in first..latest } ?: latest
    if (out.hasBeat) {
      val bar = 4 * out.periodMs
      start = snapUp(start, out.tailBars, bar).takeIf { it <= latest } ?: snapDown(start, out.tailBars, bar)
      if (start < first) return null
    }
    return Plan(
      style = Style.SMOOTH,
      triggerMs = start.roundToLong(),
      incomingStartMs = (incoming.trustedFirstSoundMs ?: 0L).coerceAtLeast(0L),
      overlapMs = FADE_MS.roundToLong(),
      incomingSpeed = 1f,
      restoreMs = 0L,
      bassSwapAt = 0.5f,
      beatFraction = 1f / 16,
      fade = true,
      reason = "fade 9 s in the last 30 s, tempos apart" + if (lastLine != null && start >= lastLine) ", after the last line" else "",
    )
  }

  /**
   * YumaPlayer's plain crossfade (MusicServiceCrossfadeMath, Copyright (C) 2026 MuwMix): equal
   * power (the next song sin, the outgoing one cos), the outgoing one ducked a further
   * -6 dB x sin^2: the two in phase peak at 1.21 instead of 1.41 (Yuma's test allows 1.25); the
   * limiter takes the rest.
   */
  fun fadeMix(p: Float): Mix {
    val a = p.coerceIn(0f, 1f) * (PI / 2)
    val s = sin(a)
    val duck = Math.pow(10.0, -6.0 * s * s / 20.0)
    return Mix(outGain = (cos(a) * duck).toFloat().coerceAtLeast(0f), inGain = s.toFloat())
  }

  private fun clubMixIn(incoming: Track, inFirstBar: Double, firstPeak: Double): Double {
    val p = incoming.periodMs
    val drumsIn = incoming.drumsInMs?.toDouble() ?: return inFirstBar
    val rel = (drumsIn - inFirstBar) / p
    val line = Math.floor(rel / 32 + 1e-6) * 32
    var m = if (rel - line <= 8 + 1e-6) line else line + 32
    // A first line only where one was heard: "none in the window" is stored as the window's end.
    val firstLine = incoming.firstVocalMs?.takeIf { it < BeatAnalyzer.VOICE_HEAD_MS - 1_000 }?.toDouble() ?: Double.MAX_VALUE
    val limit = (minOf(firstPeak, firstLine) - inFirstBar) / p - 32
    if (m > limit) m = Math.floor(maxOf(limit, 0.0) / 32) * 32
    val at = inFirstBar + maxOf(m, 0.0) * p
    // ClubCraft's only cap: 40 % of the song. The drums are measured on the whole song here, not
    // guessed from its first 20 s, so [MAX_MIX_IN_MS] (an intro-end sanity cap) does not apply.
    return if (at > incoming.durationMs * 0.4) inFirstBar else at
  }

  /** Bass swap at [Plan.bassSwapAt], within a beat: one bassline at a time, never none. */
  private fun clubMix(plan: Plan, p: Float): Mix {
    val swap = plan.bassSwapAt
    val beat = plan.beatFraction
    val s = smoothstep(ramp(p, swap - beat / 2, swap + beat / 2))
    // The outgoing song full to the swap, the next one rising under it with no bass; after it, the
    // outgoing one (no bass now) fading. The bass carries most of a club track's energy, so the
    // loudness holds: equal power on the whole signal instead sank it 3-4 dB towards the swap
    // (the next song's level counted with its bass, which is cut there).
    // Played like a DJ on a three-band EQ, a phrase at a time (four phrases of 16 beats): the next
    // song comes in on its highs (hats, percussion) with its mids held back; in the second phrase the
    // hats swap (the outgoing ones down) and the next song's mids open; the basses swap on the bar
    // in the middle; in the third phrase the outgoing song's mids go, and in the last it fades out.
    // Before, the whole blend was one bass swap under two plain fades.
    val half = swap / 2
    val base = Mix(
      outGain = kotlin.math.cos(PI / 2 * ramp(p, swap, 1f)).toFloat(),
      inGain = sin(PI / 2 * ramp(p, 0f, swap)).toFloat(),
      outBassCut = s,
      inBassCut = 1f - s,
      inMidCut = 0.7f * (1f - smoothstep(ramp(p, half, swap - beat))),
      outHighCut = 0.6f * smoothstep(ramp(p, half, swap)),
      outMidCut = 0.6f * smoothstep(ramp(p, swap + beat, swap + (1f - swap) / 2)),
    )
    // A synced blend carries no effect beyond, at most, the outgoing song thinning out under a
    // high-pass over its last 8 beats: an echo or a dark low-pass over 27 s of two songs in time
    // was heard as the volume behaving oddly ("il mix non è stato fluido").
    return when (plan.fx) {
      Fx.FILTER -> base.copy(outHighPass = 0.7f * smoothstep(ramp(p, 1f - 8 * beat, 1f)))
      else -> base
    }
  }

  /**
   * The effect of an automatic transition: varied from one pair to the next (the same pair always
   * gets the same one), among those that suit it. Manual styles keep their own.
   */
  private fun pickFx(plan: Plan, out: Track, incoming: Track?): Fx {
    if (plan.flavour != Flavour.NONE || plan.ownCurves) return Fx.NONE
    val pool = if (plan.club) CLUB_FX else if (specialEffects) EXIT_FX else PLAIN_EXIT_FX
    // Seeded by the pair: the same two songs, the same effect; spread evenly over pairs.
    // The seed scrambled first (splitmix64): pairs of similar lengths drew the same effect (five
    // tape stops in seven rap exits).
    var z = out.durationMs * 1_000_003L + (incoming?.durationMs ?: 0L) + -0x61c8864680b583ebL
    z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
    z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
    z = z xor (z ushr 31)
    return pool[Math.floorMod(z, pool.size.toLong()).toInt()]
  }

  /** The effects of a club blend, and of an exit on the one (an echo out, or a blend not synced). */
  private val CLUB_FX = listOf(Fx.NONE, Fx.FILTER)
  private val EXIT_FX = listOf(Fx.ECHO, Fx.TAPE_STOP, Fx.FILTER, Fx.ROLL)
  /** An exit with the special effects off: none, or the high-pass sweep. */
  private val PLAIN_EXIT_FX = listOf(Fx.NONE, Fx.FILTER)
  private val SPECIAL_FX = setOf(Fx.ECHO, Fx.TAPE_STOP, Fx.ROLL)

  /**
   * The special effects of an exit (echo, tape stop, beat roll): off unless the user turns them on.
   * They came in untried on the phone and were heard as the drop in quality before a mix.
   */
  @Volatile var specialEffects = false

  /**
   * The next song's build under the outgoing song from [fromMs] (a phrase start), its drop landing
   * on the phrase boundary the blend ends on: whole phrases (32 beats), as many as fit before
   * [toMs] (and the end), at least [minMs].
   */
  private fun buildIntoDrop(
    out: Track,
    incoming: Track,
    speed: Float,
    fromMs: Double,
    toMs: Double,
    tailRoomMs: Long,
    minMs: Double,
    why: String,
    /** End on [toMs] (a breakdown's end, where the outgoing drop would come) rather than start on [fromMs]. */
    alignEnd: Boolean = false,
  ): Plan? {
    val beat = out.periodMs
    val bar = 4 * beat
    var from = snapNearest(fromMs, out.tailBars, bar)
    // After the blend: the next song back to its own tempo, then the player moves to it.
    val ease = easeNeeded(speed)
    val limit = minOf(snapNearest(toMs, out.tailBars, bar) + 1, out.audibleEndMs - HANDOVER_ROOM_MS - ease)
    var beats = ((limit - from) / beat).toInt() / 32 * 32
    while (beats > 32 && beats * beat > MAX_LONG_BLEND_MS) beats -= 32
    if (beats < 32) return null
    val inPeriod = incoming.periodMs
    val inBar = 4 * inPeriod
    val inFirstBar = snapUp((incoming.trustedFirstSoundMs ?: 0L).toDouble(), incoming.headBars, inBar)
    val drop = (incoming.dropMs ?: incoming.trustedMixInMs)?.toDouble()
    var note = why
    var hotStart = false
    val dropAt =
      if (drop != null) {
        snapNearest(drop, incoming.headBars, inBar)
      } else {
        // No drop near the start (a techno intro of a minute and more): the next song from its first
        // bar, its intro (beat, no voice) under the outgoing phrases, as a DJ lays a long intro in.
        val intro = incoming.sections?.firstOrNull()?.takeIf { it.kind == SongStructure.Kind.INTRO }
        if (intro == null) {
          // It starts at full power (no intro, or no sections measured): its first bars come in
          // under the outgoing phrase's last 16 beats, bass killed and mids down, and take over on
          // the phrase boundary — how a DJ brings in a track with no intro. These pairs used to get
          // a plain fade ("no room left for a beat-matched blend") though both had a solid beat.
          beats = 16
          hotStart = true
          note = "$why, the next song starts hot: in from its first bar"
          inFirstBar + beats * inPeriod
        } else {
          val voiceAt = (incoming.firstVocalMs ?: Long.MAX_VALUE).toDouble()
          val room = minOf(intro.endMs.toDouble(), voiceAt) - inFirstBar
          while (beats > 32 && beats * inPeriod > room) beats -= 32
          if (beats * inPeriod > room) return null
          note = "$why, the next song from its first bar"
          inFirstBar + beats * inPeriod
        }
      }
    // As long as the next song's intro lasts: the blend is its build to the drop.
    while (beats > 32 && dropAt - beats * inPeriod < inFirstBar - inPeriod) beats -= 32
    // Two voices never over each other: while the outgoing song still sings on its phrase (a
    // chorus to its last bar), the next song's first line waits for that phrase to end — its verse
    // comes in where the chorus stops, not over its last lines. Its drop is where its first line
    // is, then; the blend is shortened to the intro it has before that line, and still ends on the
    // phrase boundary. Without 8 beats of intro before its voice, no blend here.
    var landing = dropAt
    // Where the blend will end: the phrase boundary (as laid out below).
    val endAt =
      when {
        alignEnd -> minOf(limit, snapNearest(toMs, out.tailBars, bar))
        hotStart -> from + floor((limit - from) / (32 * beat)).coerceAtLeast(1.0) * 32 * beat
        else -> from + beats * beat
      }
    // A voice the analysis found (in the first 20 s it reads); none there is given as the window's
    // end, which is no line at all.
    val firstLine = incoming.firstVocalMs?.takeIf { it < HEAD_WINDOW_MS - 100 }?.toDouble()
    val outSingsAt = { t: Double -> out.lastVocalMs?.let { it >= t } == true }
    if (firstLine != null && firstLine < landing - inPeriod) {
      // Where the next song's first line lands in the outgoing song's time.
      val lineAt = endAt - (landing - firstLine) / inPeriod * beat
      if (outSingsAt(lineAt + beat)) {
        landing = snapNearest(firstLine, incoming.headBars, inBar).let { if (it > firstLine + inPeriod) it - inBar else it }
        val before = landing - (inFirstBar - inPeriod)
        val options = listOf(beats, 32, 16, 8).filter { it <= beats }.distinct()
        beats = options.firstOrNull { it * inPeriod <= before } ?: return null
        note = "$note, its first line after the outgoing one's"
      }
    }
    // Nor the next song under the outgoing one's chorus: it comes in only once the outgoing song's
    // last line has ended, the blend shortened (by 8 beats at a time) to what is left of the phrase
    // after it. A song that sings to the end of its last phrase gets no blend here (an echo out on
    // the phrase instead). A 16-beat blend started halfway through the last chorus.
    // Likewise a last line only inside the last 30 s it reads (none there is given as its start).
    out.lastVocalMs?.takeIf { it > out.durationMs - TAIL_WINDOW_MS + 100 }?.toDouble()?.let { lastLine ->
      if (lastLine > endAt - beats * beat + beat / 2) {
        val room = ((endAt - lastLine) / beat).toInt() / 8 * 8
        // It sings to the end of the phrase: no blend here (never a hard cut for a voice); the
        // planner takes another point, or a longer filtered blend.
        if (room < 8) return null
        beats = minOf(beats, room)
        note = "$note, after the outgoing song's last line"
      }
    }
    if (beats * beat < minMs) return null
    val start = landing - beats * inPeriod
    if (!alignEnd && !hotStart) {
      // The blend shortened: it still ends where the outgoing phrase does.
      from = endAt - beats * beat
    }
    if (start < inFirstBar - inPeriod) return null
    if (alignEnd) {
      from = minOf(limit, snapNearest(toMs, out.tailBars, bar)) - beats * beat
    } else if (hotStart) {
      // The short blend into a hot start ends on the last whole phrase boundary after [from] that the
      // song still carries (not halfway through a phrase): its last 16 beats.
      val phrase = 32 * beat
      val phrases = floor((limit - from) / phrase).coerceAtLeast(1.0)
      from += phrases * phrase - beats * beat
    }
    // The outgoing floor lasts what is left of the song (the player must still be on it).
    val spare = out.audibleEndMs - (from + beats * beat) - HANDOVER_ROOM_MS - ease
    val fillMs = spare.toLong().coerceIn(0L, TAIL_FILL_MS)
    return Plan(
      style = Style.BEAT_MATCH,
      triggerMs = from.roundToLong(),
      incomingStartMs = start.roundToLong().coerceAtLeast(0L),
      overlapMs = (beats * beat).roundToLong(),
      incomingSpeed = speed,
      restoreMs = if (speed == 1f) 0L else (RESTORE_BEATS * beat).roundToLong(),
      // The swap late: the outgoing phrase carries the blend, the next song takes over at its drop.
      bassSwapAt = (beats - 4).toFloat() / beats,
      beatFraction = 1f / beats,
      filters = true,
      reason = "beat match $beats beats $note",
      tailFill = if (fillMs >= 1_000) tailFill(speed) else 0f,
      tailFillMs = fillMs,
      easeMs = ease.toLong(),
      dropOnCue = true,
    )
  }


  private fun smooth(
    out: Track,
    incoming: Track?,
    earliest: Long,
    fadeMs: Long,
    beatSync: Boolean = true,
    tailRoomMs: Long = 0L,
  ): Plan? {
    val bothBeat = incoming != null && out.hasBeat && incoming.hasBeat
    // Two songs with drums blend longer: the filters keep them from clashing while they overlap.
    // How far their grids are apart decides how long that can hold: past a few percent the kick of
    // one walks over the kick of the other within a bar or two, so the fade gets shorter instead of
    // becoming sixteen seconds of the two drum kits fighting.
    val apart = if (bothBeat) abs(unstretched(foldRatio(out.bpm / incoming!!.bpm)) - 1f) else 0f
    val filtered =
      when {
        apart <= 0.10f -> FILTERED_BLEND_MS
        apart <= 0.20f -> FILTERED_BLEND_MS / 2
        else -> FILTERED_BLEND_MS / 3
      }
    val unknown = incoming == null
    // A next song that is not analysed at all: nothing is known about its voices, so the fade is
    // short and filtered. A plain six-second fade of two songs with a verse each laid the two vocals
    // right over each other — the user heard exactly that on a rap pair.
    var fade =
      (if (bothBeat) maxOf(fadeMs, filtered) else if (unknown) minOf(fadeMs, 4_000L) else fadeMs)
        .coerceIn(2_000L, FILTERED_BLEND_MS)
        .toDouble()
    val hardEnd = (out.durationMs - END_MARGIN_MS - tailRoomMs).toDouble()
    val audibleEnd = out.audibleEndMs
    // A sung song with its parts known fades from between two of them, short: its next verse is
    // not laid under the next song for sixteen seconds.
    val partAt = if (out.sung) partExit(out, earliest.toDouble(), minOf(audibleEnd, hardEnd) - minOf(fade, SUNG_FADE_MS)) else null
    if (partAt != null) fade = minOf(fade, SUNG_FADE_MS)
    var trigger =
      partAt
        ?: out.trustedMixOutMs?.toDouble()?.takeIf { it + fade <= audibleEnd }
        ?: (minOf(audibleEnd, hardEnd) - fade)
    if (out.hasBeat) {
      val bar = out.periodMs * 4
      val snapped = snapNearest(trigger, out.tailBars, bar)
      if (snapped + fade <= hardEnd) trigger = snapped
    }
    trigger = maxOf(trigger, out.earliestMixOutMs, earliest.toDouble())
    val overlap = minOf(fade, hardEnd - trigger)
    if (overlap < MIN_SMOOTH_MS) return null
    // The basslines swap on a bar of the outgoing song, as a DJ does it, instead of at an
    // arbitrary point of the fade: with drums that do not line up, that one move is what keeps
    // the low end from sounding like it is being pushed around.
    val bar = out.periodMs * 4
    val bars = (overlap / bar).toInt()
    val bassSwapAt =
      if (out.hasBeat && bars >= 2) {
        ((bars / 2) * bar / overlap).toFloat().coerceIn(0.25f, 0.75f)
      } else {
        0.5f
      }
    return Plan(
      style = Style.SMOOTH,
      triggerMs = trigger.roundToLong(),
      incomingStartMs = incoming?.trustedFirstSoundMs?.coerceIn(0L, 10_000L) ?: 0L,
      overlapMs = overlap.roundToLong(),
      bassSwapAt = bassSwapAt,
      // Two beats that do not line up clash least with the drums of each thinned in turn. A next
      // song nobody measured gets the filters too: thin the outgoing first, so the two voices never
      // sit at full level over each other (that is what a plain fade of a rap pair sounded like).
      filters = bothBeat || unknown,
      reason = when {
        incoming == null -> "smooth: next not analyzed"
        !out.hasBeat || !incoming.hasBeat -> "smooth: no clear beat"
        !beatSync -> "smooth: filtered blend (beat sync off)"
        // The beat-matched blend was refused for one of two reasons, and they read very
        // differently in the log: tempos far apart, or a blend that no longer fits before the end.
        abs(unstretched(foldRatio(out.bpm / incoming.bpm)) - 1f) > MAX_TEMPO_CHANGE ->
          "smooth: tempos too far apart"
        // (The confidences for reading the log: a beat-matched blend needs 0.5 on both grids.)
        else -> "smooth: no beat-matched blend could be placed (tempos %.1f %% apart; grid confidence %.2f/%.2f)".format(
          abs(foldRatio(out.bpm / incoming.bpm) - 1f) * 100, out.confidence, incoming.confidence)
      },
    )
  }

  internal fun snapUp(value: Double, anchor: Double, period: Double): Double =
    anchor + ceil((value - anchor - 1) / period) * period

  internal fun snapDown(value: Double, anchor: Double, period: Double): Double =
    anchor + floor((value - anchor + 1) / period) * period

  internal fun snapNearest(value: Double, anchor: Double, period: Double): Double =
    anchor + floor((value - anchor) / period + 0.5) * period

  /** Volumes and filters of both songs at a point of the blend. */
  data class Mix(
    val outGain: Float,
    val inGain: Float,
    /** Bass cut on the outgoing song, 0..1. */
    val outBassCut: Float = 0f,
    /** Bass cut on the incoming song, 0..1. */
    val inBassCut: Float = 0f,
    /** High-pass sweep on the outgoing song, 0 (open) .. 1 (thin, ~900 Hz). */
    val outHighPass: Float = 0f,
    /** Low-pass sweep on the outgoing song, 0 (open) .. 1 (dull, ~700 Hz): its hi-hats and
     *  sibilance leave instead of piling onto the incoming song's. */
    val outLowPass: Float = 0f,
    /** High-pass on the incoming song, 0 (open) .. 1 (thin). */
    val inHighPass: Float = 0f,
    /** Echo send on the outgoing song (its repeats ring on after it): 0..1. */
    val outEcho: Float = 0f,
    /** Mid and high band cuts of each song's EQ, 0..1 (the bass cut is the low band's). */
    val outMidCut: Float = 0f,
    val outHighCut: Float = 0f,
    val inMidCut: Float = 0f,
    val inHighCut: Float = 0f,
    /** The outgoing song's playback rate, pitch and all (a tape stop): 1 plays, 0 has stopped. */
    val outTapeRate: Float = 1f,
  )

  /** A manual Smart Crossmix style's curves, its cue at [Plan.bassSwapAt]. */
  private fun flavourMix(plan: Plan, p: Float): Mix {
    val c = plan.bassSwapAt
    val beat = plan.beatFraction
    val bar = 4 * beat
    return when (plan.flavour) {
      Flavour.NONE -> mixAt(plan, p)
      Flavour.BASS_SWAP -> dropOnCue(plan, p)
      Flavour.ECHO_FADE -> mixAt(plan.copy(style = Style.ECHO_OUT, flavour = Flavour.NONE), p)
      Flavour.CHILL_DROP -> mixAt(plan.copy(style = Style.SMOOTH, filters = true, flavour = Flavour.NONE), p)
      Flavour.SMOOTH_BLEND -> {
        val g = EqualPowerCurve.calculateGains(p)
        val swap = smoothstep(ramp(p, c - bar / 2, c + bar / 2))
        Mix(
          outGain = g.outgoingGain,
          inGain = g.incomingGain,
          outBassCut = swap,
          inBassCut = 1f - swap,
          // Vocal-safe: one voice at a time, by the mids.
          outMidCut = 0.6f * smoothstep(ramp(p, 0.3f, 0.8f)),
          inMidCut = 0.6f * (1f - smoothstep(ramp(p, 0.2f, 0.7f))),
        )
      }
      Flavour.FILTER_SWEEP -> {
        val sweep = smoothstep(ramp(p, 0f, c))
        val land = smoothstep(ramp(p, c - beat, c))
        Mix(
          outGain = kotlin.math.cos(PI / 2 * ramp(p, c, minOf(1f, c + bar))).toFloat(),
          inGain = 0.7f * smoothstep(ramp(p, 0f, c - beat)) + 0.3f * land,
          outHighPass = 0.85f * sweep,
          outBassCut = smoothstep(ramp(p, c - bar, c)),
          inBassCut = 1f - land,
          inHighPass = 0.6f * (1f - smoothstep(ramp(p, c - bar, c))),
          inMidCut = 0.5f * (1f - land),
        )
      }
      Flavour.ENERGY_LIFT -> {
        val build = smoothstep(ramp(p, c - 2 * bar, c))
        val land = smoothstep(ramp(p, c - 0.05f * beat, c + 0.05f * beat))
        Mix(
          outGain = (1f + 0.12f * build) * (1f - smoothstep(ramp(p, c, minOf(1f, c + bar / 2)))),
          inGain = 0.5f * smoothstep(ramp(p, 0f, c - 2 * bar)) + 0.5f * land,
          outBassCut = smoothstep(ramp(p, c - 2 * bar, c - bar)),
          outHighPass = 0.9f * build,
          inBassCut = 1f - land,
          inHighPass = 0.7f * (1f - 0.5f * build) * (1f - land),
          inHighCut = 0.3f * (1f - build),
          inMidCut = 0.6f * (1f - land),
        )
      }
      Flavour.TAPE_STOP -> {
        // A bar before the one the outgoing song starts to slow (a turntable's platter stopping),
        // pitch and all, and has stopped on the one, where the next song lands.
        val stop = ramp(p, c - bar, c)
        val rate = (1f - stop).let { it * it }
        val land = smoothstep(ramp(p, c - 0.03f * beat, c + 0.05f * beat))
        Mix(
          outGain = if (p >= c) 0f else 1f - smoothstep(ramp(p, c - 0.25f * beat, c)),
          inGain = land,
          outTapeRate = if (p >= c) 0f else rate,
          outBassCut = 0.3f * stop,
        )
      }
    }
  }

  /** 3.6 kHz on the outgoing low-pass, 320 Hz on the incoming high-pass (their scales). */
  private const val OUT_DARK = 0.51f
  private const val IN_BED_HIGH_PASS = 0.73f
  /** How far the outgoing song's tail is taken out of the body once the cue has passed (air only). */
  private const val OUT_LEAVE = 0.4f
  /** The lows are pulled out of both songs for half a beat at the cue: the drop has the room. */
  private const val BASS_DIP = 0.6f
  /** The outgoing floor (automix-engine measures 0.28..0.65; a fixed middle here), and its fade. */
  private const val TAIL_FILL = 0.35f
  const val TAIL_FILL_MS = 6_480L

  /** The furthest into the next song a cut, roll or echo brings it in (its drop, its intro's end). */
  private const val MAX_ENTRY_MS = 30_000.0

  /** A drop later than this into a song is not its first drop. */
  private const val MAX_DROP_MS = 75_000L
  /** A breakdown this far into the song may be where a DJ leaves it. */
  private const val LATE_BREAKDOWN_SHARE = 0.5
  /** The shortest breakdown blend. */
  private const val MIN_BREAKDOWN_BLEND_MS = 24_000.0
  /** Sections quieter than this (of 100) are not looped. */
  private const val MIN_LOOP_ENERGY = 30
  /** Room the player needs after a transition that does not stretch the next song. */
  private const val HANDOVER_ROOM_MS = 1_500L
  /** The underwater hand-over: within the last 30 s, at most 16 s (8 s without a beat). */
  private const val UNDERWATER_WINDOW_MS = 30_000.0
  private const val UNDERWATER_MAX_MS = 16_000.0
  private const val UNDERWATER_PLAIN_MS = 8_000.0
  private const val UNDERWATER_UNMATCHED_MS = 8_500.0
  /** Yuma's plain fade: 9 s. */
  private const val FADE_MS = 9_000.0

  /** Length of an echo out, in outgoing beats: 7 bars of lead-in, a bar of repeats. */
  /** The club blend ends this long before the outgoing song does: the player is moved after it. */
  private const val CLUB_END_ROOM_MS = 4_500.0
  private const val ECHO_BEATS = 32
  /** Beats from its start to the next song's one (the echoed beat is the one before). */
  private const val ECHO_LEAD_BEATS = 28

  /** Incoming high-pass before the bass swap: about 200 Hz, its kick and bass held back. */
  private const val IN_HIGH_PASS = 0.6f

  fun mixAt(plan: Plan, progress: Float): Mix {
    val p = progress.coerceIn(0f, 1f)
    if (plan.underwater) return underwaterMix(p)
    if (plan.fade) return fadeMix(p)
    if (plan.flavour != Flavour.NONE) return flavourMix(plan, p)
    if (plan.club) return clubMix(plan, p)
    if (plan.style == Style.BEAT_MATCH && plan.dropOnCue) return dropOnCue(plan, p)
    if (plan.style == Style.ECHO_OUT) {
      // Bars 1-3: the next song rises thin under the outgoing phrase, which thins out. The last
      // beat before the one: the outgoing song into the echo, its dry sound gone with it. On the
      // one: the next song whole, the repeats ringing over it, darker each time.
      val beat = plan.beatFraction
      val one = plan.bassSwapAt
      val echoFrom = one - beat
      return Mix(
        outGain = 1f - smoothstep(ramp(p, echoFrom + 0.8f * beat, one + 0.1f * beat)),
        inGain = 0.6f * smoothstep(ramp(p, 0f, echoFrom)) + 0.4f * smoothstep(ramp(p, echoFrom, one + 0.05f * beat)),
        // The echo only as a special effect (see [specialEffects]): otherwise it leaves dry on the one.
        outEcho = if (plan.fx in SPECIAL_FX && p in echoFrom..one) 0.8f else 0f,
        outBassCut = smoothstep(ramp(p, 0.3f, echoFrom)),
        inBassCut = 1f - smoothstep(ramp(p, one - 0.02f * beat, one + 0.05f * beat)),
        outHighPass = 0.45f * smoothstep(ramp(p, 0.2f, one)),
        outLowPass = 0.5f * smoothstep(ramp(p, one, 1f)),
        inHighPass = 0.6f * (1f - smoothstep(ramp(p, echoFrom, one + 0.05f * beat))),
        inHighCut = 0.4f * (1f - smoothstep(ramp(p, 0f, one))),
      )
    }
    if (plan.style == Style.CUT) {
      // On the one: the outgoing song stops (a few ms, no click), the next one starts.
      return Mix(
        outGain = 1f - smoothstep(ramp(p, 0f, 0.06f)),
        inGain = smoothstep(ramp(p, 0f, 0.02f)),
      )
    }
    if (plan.style == Style.LOOP_ROLL) {
      // Bar 1: the next song's build comes up thin under the outgoing phrase's last bar.
      // Bar 2 (the roll): the outgoing song thins out (bass gone, high-pass rising), the next one
      // rises, and lands whole, bass and all, on the one after the roll.
      val roll = ramp(p, 0.5f, 1f)
      return Mix(
        outGain = 1f - 0.45f * smoothstep(roll),
        inGain = 0.55f * smoothstep(ramp(p, 0f, 0.5f)) + 0.45f * smoothstep(ramp(p, 0.5f, 1f)),
        outBassCut = smoothstep(ramp(p, 0.5f, 0.7f)),
        inBassCut = if (p < 0.995f) 1f else 0f,
        outHighPass = 0.85f * smoothstep(roll),
        inHighPass = if (p < 0.995f) 0.7f * (1f - 0.6f * smoothstep(roll)) else 0f,
        inHighCut = 0.4f * (1f - smoothstep(ramp(p, 0.2f, 0.99f))),
      )
    }
    if (plan.style == Style.SMOOTH) {
      val g = EqualPowerCurve.calculateGains(p)
      if (!plan.filters) return Mix(g.outgoingGain, g.incomingGain)
      // Two beats that do not line up must not be heard at full range together: the outgoing
      // song dulls first (its drums and highs go under a low-pass), the incoming one comes up
      // after it, thin, and fills out; one bassline at a time, swapped on a bar.
      val swap = smoothstep(ramp(p, plan.bassSwapAt - 0.075f, plan.bassSwapAt + 0.075f))
      // And one voice at a time: the mids (where a voice lives) of the outgoing song drop out as
      // the fade goes on, and the incoming one's stay held back until it has taken over. Two vocals
      // at full level over each other is what made these fades unlistenable on a rap pair.
      val outVoice = smoothstep(ramp(p, 0.15f, 0.75f))
      val inVoice = 1f - smoothstep(ramp(p, 0.45f, 0.95f))
      return Mix(
        outGain = kotlin.math.cos(PI / 2 * ramp(p, 0.35f, 1f)).toFloat(),
        inGain = sin(PI / 2 * ramp(p, 0.25f, 0.85f)).toFloat(),
        outBassCut = swap,
        inBassCut = 1f - swap,
        outLowPass = 0.9f * smoothstep(ramp(p, 0f, 0.5f)),
        inHighPass = 0.55f * (1f - smoothstep(ramp(p, 0.3f, 0.8f))),
        outMidCut = 0.85f * outVoice,
        inMidCut = 0.7f * inVoice,
      )
    }
    return handOver(plan, p)
  }

  /**
   * The long blend's hand-over, after automix-engine's stem curves (LGPL-2.1; there per stem, here
   * per band with the EQ and filters). Over the blend's bars, the cue being where the next song
   * takes over (its drop):
   * - the next song comes in in layers: its mids first, high-passed (320 Hz) until shortly before
   *   the cue, its drums, then its bass from bar 2, all of it whole by the cue;
   * - the outgoing song's mids start to go at bar 2, its drums and bass from a bar or so before the
   *   cue, down to a floor ([Plan.tailFill]), then the rest of the way after the cue; its highs are
   *   dulled (3.6 kHz low-pass) in the second half and open again by the end;
   * - one bassline at a time around the cue.
   */
  private fun handOver(plan: Plan, p: Float): Mix {
    val total = 0.25f / plan.beatFraction // bars
    val k = total / 8f
    val bars = p * total
    val cue = plan.bassSwapAt * total
    val tail = minOf(7.5f * k, cue + 0.45f * k)
    fun fi(s: Float, e: Float) = sin(PI / 2 * smoothstep(ramp(bars, s, e))).toFloat()
    fun fo(s: Float, e: Float) = kotlin.math.cos(PI / 2 * smoothstep(ramp(bars, s, e))).toFloat()
    val fill = plan.tailFill
    fun floor(x: Float) = fill + (1 - fill) * x
    val outMids = floor(0.72f * fo(tail, total) + 0.28f * fo(2f * k, tail))
    val outDrums = floor(0.68f * fo(tail, total) + 0.32f * fo(maxOf(3f * k, cue - 2.5f * k), tail))
    // The basslines cross over a bar at the cue (there over ~1.5 bars): one at a time, as asked.
    val outBass = fo(maxOf(2f * k, cue - 1f * k), minOf(7.7f * k, cue + 0.15f * k))
    val outGain = maxOf(outMids, outDrums)
    val inMids = fi(0.35f * k, minOf(7.5f * k, cue + 0.25f * k))
    val inDrums = fi(0.75f * k, minOf(7.7f * k, cue + 0.15f * k))
    val inBass = fi(maxOf(2f * k, cue - 1f * k), minOf(7.7f * k, cue + 0.15f * k))
    val inGain = maxOf(inMids, inDrums)
    // A DJ's hand-over: the lows are pulled out of both songs for half a beat either side of the
    // cue, so the next song's drop lands with the bass to itself — the room, and one bassline.
    val dip =
      BASS_DIP *
        smoothstep(ramp(bars, cue - 0.3f * k, cue - 0.05f * k)) *
        (1f - smoothstep(ramp(bars, cue + 0.05f * k, cue + 0.3f * k)))
    // No echo throw here: its repeats are beat-synced but they ring over the next song's first
    // bars, and the blend reads as out of time. The echo-out style keeps it for its own effect.
    // The last bar before the cue: its body lifts away (a high-pass), so the hand-over is a build
    // rather than a level going down; after the cue what is left of it is air over the next song.
    val lift = 0.35f * smoothstep(ramp(bars, cue - 1.2f * k, cue - 0.15f * k))
    val leave = OUT_LEAVE * fi(cue + 0.1f * k, minOf(cue + 2.5f * k, total))
    return Mix(
      outGain = outGain,
      inGain = inGain,
      // The bass band as a share of each song's gain: one bassline at a time, none under the floor.
      outBassCut = maxOf((1f - outBass / outGain.coerceAtLeast(1e-3f)).coerceIn(0f, 1f), dip),
      inBassCut = maxOf((1f - inBass / inGain.coerceAtLeast(1e-3f)).coerceIn(0f, 1f), dip),
      outMidCut = (1f - outMids / outGain.coerceAtLeast(1e-3f)).coerceIn(0f, 1f),
      // The same band on the next song, the other way round: its mids (its voice) are held back
      // until it has taken over. One mid band, one voice at a time — the EQ a DJ rides.
      inMidCut = (1f - inMids / inGain.coerceAtLeast(1e-3f)).coerceIn(0f, 1f),
      // Its drums are dulled a bar earlier than they used to be, then its highs close: what is left
      // of it by the cue is air over the next song, not a second drum kit.
      outLowPass = OUT_DARK * fi(3f * k, 6.5f * k) * fo(7f * k, total),
      outHighPass = maxOf(lift, leave),
      inHighPass = IN_BED_HIGH_PASS * (1f - fi(1.5f * k, cue + 0.25f * k)),
    )
  }

  /**
   * A DJ's hand-over into the next song's drop, with the EQ only (no stems): the next song comes up
   * under the outgoing phrase with its bass killed and its mids down; over the last two bars before
   * the drop the outgoing highs go (the hats pass to the next song) and the next song's mids come
   * up; on the drop the basslines swap within a beat and the outgoing song leaves within a bar.
   */
  private fun dropOnCue(plan: Plan, p: Float): Mix {
    val beat = plan.beatFraction
    val bar = 4 * beat
    val cue = plan.bassSwapAt
    val lead = (cue - 2 * bar).coerceAtLeast(0f)
    val swap = smoothstep(ramp(p, cue - beat, cue))
    val inGain = 0.85f * sin(PI / 2 * ramp(p, 0f, lead)).toFloat() + 0.15f * smoothstep(ramp(p, lead, cue))
    val outGain =
      (1f - 0.15f * smoothstep(ramp(p, lead, cue))) * kotlin.math.cos(PI / 2 * ramp(p, cue, minOf(1f, cue + bar))).toFloat()
    return Mix(
      outGain = outGain,
      inGain = inGain,
      outBassCut = swap,
      inBassCut = 1f - swap,
      outHighCut = 0.7f * smoothstep(ramp(p, lead, cue)),
      // Two voices are never heard at once: the next song's mids stay well down until the lead, the
      // outgoing ones (its voice) go over the last two bars, not only the last one.
      outMidCut = 0.6f * smoothstep(ramp(p, lead, cue)),
      inMidCut = 0.8f * (1f - smoothstep(ramp(p, lead, cue))),
    )
  }

  /** The outgoing song's floor at the end of a blend: only when nothing is stretched (no drift). */
  private fun tailFill(speed: Float): Float = if (withStems && abs(speed - 1f) < 0.015f) TAIL_FILL else 0f

  /** The old band-by-band hand-over (kept for reference in tests of other styles). */
  @Suppress("unused")
  private fun legacyHandOver(plan: Plan, p: Float): Mix {
    // A DJ's hand-over, band by band, so no band ever sounds twice:
    // - highs: the outgoing song's go (low-pass sweep) while the incoming one comes up, by the swap;
    // - bass: one bassline at a time, swapped over one bar on the phrase boundary;
    // - mids: the incoming song is thin (high-pass) until the swap, the outgoing one fades after it.
    val bar = 4 * plan.beatFraction
    val swapAt = plan.bassSwapAt
    val swap = smoothstep(ramp(p, swapAt, swapAt + bar))
    val open = smoothstep(ramp(p, swapAt / 2, swapAt + bar))
    // The incoming song rises to full by the swap; the outgoing one holds, then fades out after it.
    val inGain = sin(PI / 2 * ramp(p, 0f, swapAt)).toFloat()
    val outGain = kotlin.math.cos(PI / 2 * (0.25f * ramp(p, 0f, swapAt) + 0.75f * ramp(p, swapAt, 1f))).toFloat()
    // Its highs out by the swap (cutoff about 2 kHz), then the rest of the way.
    val outLowPass = 0.65f * smoothstep(ramp(p, 0.1f * swapAt, swapAt)) + 0.35f * smoothstep(ramp(p, swapAt, 1f))
    return Mix(
      outGain = outGain,
      inGain = inGain,
      outBassCut = swap,
      inBassCut = 1f - swap,
      outLowPass = outLowPass,
      inHighPass = IN_HIGH_PASS * (1f - open),
      // The mids handed over around the swap, like a DJ's mid knobs: one lead, one voice at a time.
      outMidCut = 0.7f * smoothstep(ramp(p, swapAt, swapAt + 2 * bar)),
      inMidCut = 0.5f * (1f - smoothstep(ramp(p, swapAt - bar, swapAt + bar))),
    )
  }

  private fun smoothstep(t: Float): Float = t * t * (3 - 2 * t)

  private fun ramp(x: Float, from: Float, to: Float): Float =
    if (to <= from) (if (x >= to) 1f else 0f) else ((x - from) / (to - from)).coerceIn(0f, 1f)
}
