package com.meshrescue.app.core.common

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UuidV7GeneratorTest {
  @Test
  fun nextId_generatesValidRfc9562Version7AndVariant() {
    val generator = UuidV7Generator(timeProvider = { 1_735_200_000_000L })
    val id = generator.nextId()
    val parsed = UUID.fromString(id)

    assertEquals(7, parsed.version())
    assertEquals(2, parsed.variant())
  }

  @Test
  fun nextId_generatesUniqueAndMonotonicallyOrderedIdsWithinSameMillisecond() {
    val generator = UuidV7Generator(timeProvider = { 1_735_200_000_000L })
    val ids = (1..500).map { generator.nextId() }

    assertEquals(500, ids.toSet().size)
    for (i in 1 until ids.size) {
      assertTrue(
        "Expected ${ids[i - 1]} < ${ids[i]}",
        ids[i - 1] < ids[i],
      )
    }
  }

  @Test
  fun nextId_ordersAcrossAdvancingTimestampsAndRoundTripsBytes() {
    var now = 1_735_200_000_000L
    val generator = UuidV7Generator(timeProvider = { now })

    val earlier = generator.nextId()
    now += 50L
    val later = generator.nextId()

    assertTrue(earlier < later)
    val bytes = UuidV7Generator.toBytes(earlier)
    assertEquals(16, bytes.size)
    assertEquals(earlier, UuidV7Generator.fromBytes(bytes))
  }

  @Test
  fun nextId_maintainsMonotonicOrderWhenClockRollsBackWithinProcess() {
    var now = 1_735_200_010_000L
    val generator = UuidV7Generator(timeProvider = { now })

    val first = generator.nextId()
    now -= 5_000L
    val second = generator.nextId()

    assertTrue("Expected $first < $second despite rollback", first < second)
  }

  @Test(expected = IllegalArgumentException::class)
  fun nextId_rejectsNegativeTimestamp() {
    val generator = UuidV7Generator(timeProvider = { -1L })
    generator.nextId()
  }

  @Test(expected = IllegalArgumentException::class)
  fun nextId_rejectsTimestampExceeding48Bits() {
    val generator = UuidV7Generator(timeProvider = { 1L shl 48 })
    generator.nextId()
  }

  @Test
  fun nextId_isThreadSafeUnderConcurrentGeneration() {
    val generator = UuidV7Generator(timeProvider = { 1_735_200_000_000L })
    val threads = 8
    val perThread = 50
    val pool = Executors.newFixedThreadPool(threads)
    val latch = CountDownLatch(threads)
    val generated = ConcurrentHashMap.newKeySet<String>()

    repeat(threads) {
      pool.submit {
        try {
          repeat(perThread) {
            generated.add(generator.nextId())
          }
        } finally {
          latch.countDown()
        }
      }
    }

    assertTrue(latch.await(5, TimeUnit.SECONDS))
    pool.shutdown()
    assertEquals(threads * perThread, generated.size)
  }
}
