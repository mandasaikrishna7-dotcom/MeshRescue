package com.meshrescue.app.communication.bluetooth

sealed interface ScanRateLimitDecision {
  data class Allowed(val slotTimestampMs: Long) : ScanRateLimitDecision

  data class Throttled(val retryAfterMs: Long) : ScanRateLimitDecision
}

/**
 * Thread-safe sliding-window rate limiter enforcing Android's OS limit of at most
 * 5 BLE `startScan()` operations within any 30,000 ms window.
 *
 * Rejected attempts and rolled-back starts are never counted toward active starts.
 */
class BleScanRateLimiter(
  private val maxStartsPerWindow: Int = DEFAULT_MAX_STARTS_PER_WINDOW,
  private val windowMs: Long = DEFAULT_WINDOW_MS,
  private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
  init {
    require(maxStartsPerWindow >= 1) { "maxStartsPerWindow must be >= 1" }
    require(windowMs >= 1L) { "windowMs must be >= 1" }
  }

  private val lock = Any()
  private val startTimestamps = ArrayDeque<Long>(maxStartsPerWindow)

  fun tryAcquireStartSlot(): ScanRateLimitDecision =
    synchronized(lock) {
      val now = clockMs()
      evictExpiredLocked(now)
      if (startTimestamps.size >= maxStartsPerWindow) {
        val oldest = startTimestamps.first()
        val retryAfter = maxOf(1L, (oldest + windowMs) - now)
        ScanRateLimitDecision.Throttled(retryAfter)
      } else {
        startTimestamps.addLast(now)
        ScanRateLimitDecision.Allowed(now)
      }
    }

  /**
   * Removes an acquired slot timestamp when `startScan()` failed synchronously
   * before reaching the Bluetooth stack.
   */
  fun releaseFailedStart(slotTimestampMs: Long): Boolean =
    synchronized(lock) {
      val idx = startTimestamps.lastIndexOf(slotTimestampMs)
      if (idx >= 0) {
        startTimestamps.removeAt(idx)
        true
      } else {
        false
      }
    }

  fun activeStartsInWindow(): Int =
    synchronized(lock) {
      evictExpiredLocked(clockMs())
      startTimestamps.size
    }

  fun reset() =
    synchronized(lock) {
      startTimestamps.clear()
    }

  private fun evictExpiredLocked(nowMs: Long) {
    while (startTimestamps.isNotEmpty()) {
      val oldest = startTimestamps.first()
      if ((nowMs - oldest) >= windowMs) {
        startTimestamps.removeFirst()
      } else {
        break
      }
    }
  }

  companion object {
    const val DEFAULT_MAX_STARTS_PER_WINDOW = 5
    const val DEFAULT_WINDOW_MS = 30_000L
  }
}
