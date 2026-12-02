package echo.music.iad1tya.playback.mix

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Analysis ahead of playback for a Mix: the songs still to come are analyzed in the background,
 * one at a time and the next one first, so every transition finds both songs' beat grid, key,
 * phrases and voices ready (stored with the analysis, so a song is analyzed once).
 *
 * It spares the phone: on low battery or with data saver on only the next song is analyzed, on a
 * metered network the next [METERED_AHEAD]; the rest waits for the limits to lift (checked again
 * every [RECHECK_MS], or at once on [wake]). A song that fails is tried [MAX_TRIES] times a session.
 */
class AnalysisQueue(
  /** Whether a song already has a current analysis stored. */
  private val isReady: suspend (String) -> Boolean,
  /** Analyzes a song (fetching it if needed); true once its analysis is stored. */
  private val analyze: suspend (String) -> Boolean,
  private val limits: () -> Limits = { Limits() },
  private val log: (String) -> Unit = {},
) {
  data class Limits(
    val lowBattery: Boolean = false,
    val dataSaver: Boolean = false,
    val metered: Boolean = false,
  ) {
    /** How many of the songs to come may be analyzed now. */
    val ahead: Int
      get() =
        when {
          lowBattery || dataSaver -> 1
          metered -> METERED_AHEAD
          else -> Int.MAX_VALUE
        }
  }

  @Volatile private var upcoming: List<String> = emptyList()
  private val wakeUp = Channel<Unit>(Channel.CONFLATED)
  private val ready = HashSet<String>()
  private val tries = HashMap<String, Int>()
  private var lastProgress: String? = null

  /** The songs still to come, in play order, the next one first. */
  fun setUpcoming(ids: List<String>) {
    val distinct = ids.distinct()
    if (distinct == upcoming) return
    upcoming = distinct
    wakeUp.trySend(Unit)
  }

  /** The limits may have changed (charger plugged in, network changed): look again now. */
  fun wake() {
    wakeUp.trySend(Unit)
  }

  /** Runs until cancelled. */
  suspend fun run() {
    while (true) {
      val id = nextToAnalyze()
      if (id == null) {
        withTimeoutOrNull(RECHECK_MS) { wakeUp.receive() }
        continue
      }
      val ok = runCatching { analyze(id) }.getOrElse { e ->
        if (e is kotlinx.coroutines.CancellationException) throw e
        false
      }
      if (ok) ready += id else tries[id] = (tries[id] ?: 0) + 1
      if (!ok) log("analysis queue: $id failed (try ${tries[id]} of $MAX_TRIES)")
      progress()
    }
  }

  /** The first song to come, within the limits, not analyzed yet and not given up on. */
  internal suspend fun nextToAnalyze(): String? {
    val list = upcoming
    val allowed = list.take(limits().ahead)
    for (id in allowed) {
      if (id in ready) continue
      if ((tries[id] ?: 0) >= MAX_TRIES) continue
      if (isReady(id)) {
        ready += id
        continue
      }
      return id
    }
    progress()
    return null
  }

  private fun progress() {
    val list = upcoming
    val line = "analysis queue: ${list.count { it in ready }}/${list.size} ready" +
      limits().let { l ->
        when {
          l.lowBattery -> " (low battery: only the next song)"
          l.dataSaver -> " (data saver: only the next song)"
          l.metered && list.size > METERED_AHEAD -> " (mobile data: the next $METERED_AHEAD songs)"
          else -> ""
        }
      }
    if (line != lastProgress) {
      lastProgress = line
      log(line)
    }
  }

  companion object {
    const val METERED_AHEAD = 3
    const val MAX_TRIES = 2
    const val RECHECK_MS = 60_000L
  }
}
