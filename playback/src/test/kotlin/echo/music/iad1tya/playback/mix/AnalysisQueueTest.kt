package echo.music.iad1tya.playback.mix

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnalysisQueueTest {

  private class Fake {
    val stored = HashSet<String>()
    val analyzed = ArrayList<String>()
    val failing = HashSet<String>()
    val logs = ArrayList<String>()
    var limits = AnalysisQueue.Limits()
    var running = 0
    var maxRunning = 0

    fun queue() =
      AnalysisQueue(
        isReady = { it in stored },
        analyze = { id ->
          running++
          maxRunning = maxOf(maxRunning, running)
          delay(1_000)
          running--
          analyzed += id
          if (id in failing) false else stored.add(id)
        },
        limits = { limits },
        log = { logs += it },
      )
  }

  private fun TestScope.start(q: AnalysisQueue) = backgroundScope.launch { q.run() }

  @Test
  fun theSongsToComeAreAnalyzedInOrderOneAtATime() = runTest {
    val f = Fake()
    val q = f.queue()
    start(q)
    q.setUpcoming(listOf("b", "c", "d"))
    advanceTimeBy(10_000)
    assertEquals(listOf("b", "c", "d"), f.analyzed)
    assertEquals(1, f.maxRunning)
    assertTrue(f.logs.toString(), "analysis queue: 3/3 ready" in f.logs)
  }

  @Test
  fun songsAlreadyAnalyzedAreSkipped() = runTest {
    val f = Fake()
    f.stored += "c"
    val q = f.queue()
    start(q)
    q.setUpcoming(listOf("b", "c", "d"))
    advanceTimeBy(10_000)
    assertEquals(listOf("b", "d"), f.analyzed)
  }

  @Test
  fun onLowBatteryOnlyTheNextSongUntilItLifts() = runTest {
    val f = Fake()
    f.limits = AnalysisQueue.Limits(lowBattery = true)
    val q = f.queue()
    start(q)
    q.setUpcoming(listOf("b", "c", "d"))
    advanceTimeBy(10_000)
    assertEquals(listOf("b"), f.analyzed)
    assertTrue(f.logs.toString(), f.logs.any { "low battery" in it })
    f.limits = AnalysisQueue.Limits()
    q.wake()
    advanceTimeBy(10_000)
    assertEquals(listOf("b", "c", "d"), f.analyzed)
  }

  @Test
  fun theLimitsAreCheckedAgainByThemselves() = runTest {
    val f = Fake()
    f.limits = AnalysisQueue.Limits(dataSaver = true)
    val q = f.queue()
    start(q)
    q.setUpcoming(listOf("b", "c"))
    advanceTimeBy(5_000)
    assertEquals(listOf("b"), f.analyzed)
    f.limits = AnalysisQueue.Limits()
    advanceTimeBy(AnalysisQueue.RECHECK_MS + 5_000)
    assertEquals(listOf("b", "c"), f.analyzed)
  }

  @Test
  fun onMobileDataOnlyTheNextFew() = runTest {
    val f = Fake()
    f.limits = AnalysisQueue.Limits(metered = true)
    val q = f.queue()
    start(q)
    q.setUpcoming(listOf("b", "c", "d", "e", "f"))
    advanceTimeBy(20_000)
    assertEquals(listOf("b", "c", "d"), f.analyzed)
  }

  @Test
  fun aSkipPutsTheNewNextSongFirst() = runTest {
    val f = Fake()
    val q = f.queue()
    start(q)
    q.setUpcoming(listOf("b", "c", "d", "e"))
    advanceTimeBy(500) // "b" is being analyzed
    q.setUpcoming(listOf("e", "d"))
    advanceTimeBy(10_000)
    // "b" finishes (never cut off mid-fetch), then the new next song comes first.
    assertEquals(listOf("b", "e", "d"), f.analyzed)
  }

  @Test
  fun aFailingSongIsTriedTwiceThenLeft() = runTest {
    val f = Fake()
    f.failing += "c"
    val q = f.queue()
    start(q)
    q.setUpcoming(listOf("b", "c", "d"))
    advanceTimeBy(20_000)
    runCurrent()
    assertEquals(listOf("b", "c", "c", "d"), f.analyzed)
    assertTrue(f.logs.toString(), "analysis queue: 2/3 ready" in f.logs)
  }
}
