package com.meshrescue.app.communication.bluetooth

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BleScanRateLimiterTest {

  @Test
  fun rateLimiter_allowsUpTo5StartsIn30sAndDoesNotCountRejectedAttempts() {
    var nowMs = 10_000L
    val limiter = BleScanRateLimiter(clockMs = { nowMs })

    // First 5 starts succeed within window
    for (i in 0 until 5) {
      val decision = limiter.tryAcquireStartSlot()
      assertEquals(ScanRateLimitDecision.Allowed(10_000L), decision)
    }
    assertEquals(5, limiter.activeStartsInWindow())

    // 6th and 7th rejected attempts at +10s and +29,999ms must be throttled and NOT consume window slots
    nowMs = 20_000L
    val throttled1 = limiter.tryAcquireStartSlot() as ScanRateLimitDecision.Throttled
    assertEquals(20_000L, throttled1.retryAfterMs)
    assertEquals(5, limiter.activeStartsInWindow())

    nowMs = 39_999L
    val throttled2 = limiter.tryAcquireStartSlot() as ScanRateLimitDecision.Throttled
    assertEquals(1L, throttled2.retryAfterMs)
    assertEquals(5, limiter.activeStartsInWindow())

    // Exactly at t0 + 30_000ms, expired slots are evicted and new start succeeds
    nowMs = 40_000L
    assertEquals(0, limiter.activeStartsInWindow())
    assertEquals(ScanRateLimitDecision.Allowed(40_000L), limiter.tryAcquireStartSlot())
    assertEquals(1, limiter.activeStartsInWindow())
  }

  @Test
  fun rateLimiter_slidingWindowEvictsIndividualOlderStartsAndSupportsFailedRollback() {
    var nowMs = 1_000L
    val limiter = BleScanRateLimiter(clockMs = { nowMs })

    assertTrue(limiter.tryAcquireStartSlot() is ScanRateLimitDecision.Allowed) // 1,000
    nowMs = 5_000L
    assertTrue(limiter.tryAcquireStartSlot() is ScanRateLimitDecision.Allowed) // 5,000
    nowMs = 10_000L
    assertTrue(limiter.tryAcquireStartSlot() is ScanRateLimitDecision.Allowed) // 10,000
    nowMs = 15_000L
    assertTrue(limiter.tryAcquireStartSlot() is ScanRateLimitDecision.Allowed) // 15,000
    nowMs = 20_000L
    val failedSlot = limiter.tryAcquireStartSlot() as ScanRateLimitDecision.Allowed // 20,000

    // Roll back synchronous OS start failure -> slot freed cleanly
    assertTrue(limiter.releaseFailedStart(failedSlot.slotTimestampMs))
    assertEquals(4, limiter.activeStartsInWindow())

    nowMs = 22_000L
    assertTrue(limiter.tryAcquireStartSlot() is ScanRateLimitDecision.Allowed) // 22,000 (5 active)
    assertTrue(limiter.tryAcquireStartSlot() is ScanRateLimitDecision.Throttled)

    // At 31,000ms, 1,000ms expires (4 active remaining), allowing 1 more start
    nowMs = 31_000L
    assertEquals(4, limiter.activeStartsInWindow())
    assertTrue(limiter.tryAcquireStartSlot() is ScanRateLimitDecision.Allowed)
    assertTrue(limiter.tryAcquireStartSlot() is ScanRateLimitDecision.Throttled)
  }

  @Test
  fun rateLimiter_concurrentAcquisition_neverExceeds5StartsInWindow() {
    val limiter = BleScanRateLimiter(clockMs = { 50_000L })
    val pool = Executors.newFixedThreadPool(10)
    val startGate = CountDownLatch(1)
    val doneGate = CountDownLatch(10)
    val allowedCount = AtomicInteger(0)
    val throttledCount = AtomicInteger(0)

    repeat(10) {
      pool.submit {
        startGate.await()
        repeat(5) {
          when (limiter.tryAcquireStartSlot()) {
            is ScanRateLimitDecision.Allowed -> allowedCount.incrementAndGet()
            is ScanRateLimitDecision.Throttled -> throttledCount.incrementAndGet()
          }
        }
        doneGate.countDown()
      }
    }

    startGate.countDown()
    assertTrue(doneGate.await(10, TimeUnit.SECONDS))
    pool.shutdownNow()
    assertEquals(5, allowedCount.get())
    assertEquals(45, throttledCount.get())
    assertEquals(5, limiter.activeStartsInWindow())
  }

  @Test
  fun rateLimiter_rejectsInvalidConstructorArguments() {
    assertThrows(IllegalArgumentException::class.java) {
      BleScanRateLimiter(maxStartsPerWindow = 0)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleScanRateLimiter(maxStartsPerWindow = -2)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleScanRateLimiter(windowMs = 0L)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleScanRateLimiter(windowMs = -100L)
    }
  }

  @Test
  fun rateLimiter_unknownTimestampRollbackAndReset_behaveSafely() {
    var nowMs = 5_000L
    val limiter = BleScanRateLimiter(clockMs = { nowMs })

    val first = limiter.tryAcquireStartSlot() as ScanRateLimitDecision.Allowed
    nowMs = 6_000L
    val second = limiter.tryAcquireStartSlot() as ScanRateLimitDecision.Allowed
    assertEquals(2, limiter.activeStartsInWindow())

    // Unknown timestamp must return false and preserve existing active starts
    assertFalse(limiter.releaseFailedStart(999_999L))
    assertEquals(2, limiter.activeStartsInWindow())

    // Valid rollback removes only the matching slot
    assertTrue(limiter.releaseFailedStart(first.slotTimestampMs))
    assertEquals(1, limiter.activeStartsInWindow())
    assertFalse(limiter.releaseFailedStart(first.slotTimestampMs))
    assertEquals(1, limiter.activeStartsInWindow())
    assertTrue(limiter.releaseFailedStart(second.slotTimestampMs))
    assertEquals(0, limiter.activeStartsInWindow())

    // Fill window completely, reset, and confirm fresh burst succeeds immediately
    repeat(5) {
      nowMs += 100L
      assertTrue(limiter.tryAcquireStartSlot() is ScanRateLimitDecision.Allowed)
    }
    assertTrue(limiter.tryAcquireStartSlot() is ScanRateLimitDecision.Throttled)

    limiter.reset()
    assertEquals(0, limiter.activeStartsInWindow())
    repeat(5) {
      assertTrue(limiter.tryAcquireStartSlot() is ScanRateLimitDecision.Allowed)
    }
    assertTrue(limiter.tryAcquireStartSlot() is ScanRateLimitDecision.Throttled)
  }

  @Test
  fun rateLimiter_exactWindowBoundaryAndRetryAfterComputation_areAccurate() {
    var nowMs = 1_000L
    val limiter = BleScanRateLimiter(maxStartsPerWindow = 2, windowMs = 30_000L, clockMs = { nowMs })

    assertEquals(ScanRateLimitDecision.Allowed(1_000L), limiter.tryAcquireStartSlot())
    nowMs = 12_345L
    assertEquals(ScanRateLimitDecision.Allowed(12_345L), limiter.tryAcquireStartSlot())

    // Immediate throttle reports time until oldest (1_000 + 30_000 = 31_000) expires
    val throttledNow = limiter.tryAcquireStartSlot() as ScanRateLimitDecision.Throttled
    assertEquals(18_655L, throttledNow.retryAfterMs)

    // 1 ms before expiry -> still throttled with retryAfterMs == 1L
    nowMs = 30_999L
    val throttledBoundary = limiter.tryAcquireStartSlot() as ScanRateLimitDecision.Throttled
    assertEquals(1L, throttledBoundary.retryAfterMs)
    assertEquals(2, limiter.activeStartsInWindow())

    // Exact boundary -> oldest (1_000) evicted, allowing 1 new start; 12_345 remains active
    nowMs = 31_000L
    assertEquals(1, limiter.activeStartsInWindow())
    assertEquals(ScanRateLimitDecision.Allowed(31_000L), limiter.tryAcquireStartSlot())
    assertEquals(2, limiter.activeStartsInWindow())

    // Next attempt throttles until 12_345 + 30_000 = 42_345 -> retryAfterMs = 11_345L
    val throttledSecond = limiter.tryAcquireStartSlot() as ScanRateLimitDecision.Throttled
    assertEquals(11_345L, throttledSecond.retryAfterMs)
  }
}
