package com.meshrescue.app.communication.bluetooth

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BlePacketFramerTest {

  @Test
  fun mtuValidation_rejectsBelow23AndAbove512AndAccepts23To512() {
    listOf(-1, 0, 10, 22, 513).forEach { invalidMtu ->
      assertThrows(IllegalArgumentException::class.java) {
        BlePacketFramer.maxChunkDataBytes(invalidMtu)
      }
      assertThrows(IllegalArgumentException::class.java) {
        BlePacketFramer.chunkPayload(
          streamId = 0,
          payloadBytes = byteArrayOf(0x01, 0x02),
          attMtu = invalidMtu,
          channelSpec = BleLinkChannelSpec.ENCRYPTED_DATA,
        )
      }
    }

    assertEquals(14, BlePacketFramer.maxChunkDataBytes(23))
    assertEquals(503, BlePacketFramer.maxChunkDataBytes(512))
  }

  @Test
  fun chunkAndReassemble_maxSizesAtMtu23AndMtu512_roundTripCleanly() {
    var nowMs = 1_000L
    val reassemblerData = ChunkReassembler(BleLinkChannelSpec.ENCRYPTED_DATA) { nowMs }
    val allocator = BleStreamIdAllocator()

    // Max ENCRYPTED_DATA (4,136 B) at MTU 23 -> exact 296 chunks (14 B each except last)
    val maxDataPayload = ByteArray(BleProtocolConstants.MAX_ENCRYPTED_LINK_UNIT_BYTES) { (it and 0xFF).toByte() }
    val stream0 = allocator.allocateNext()
    assertEquals(0, stream0)
    val chunks0 = BlePacketFramer.chunkPayload(stream0, maxDataPayload, attMtu = 23, BleLinkChannelSpec.ENCRYPTED_DATA)
    assertEquals(296, chunks0.size)

    var lastOutcome: ChunkReassemblyOutcome? = null
    chunks0.forEach { chunk ->
      lastOutcome = reassemblerData.onChunkReceived(chunk)
    }
    assertEquals(ChunkReassemblyOutcome.Complete(0, maxDataPayload), lastOutcome)

    // Subsequent stream increments monotonically at MTU 512 -> 9 chunks
    val stream1 = allocator.allocateNext()
    assertEquals(1, stream1)
    val chunks1 = BlePacketFramer.chunkPayload(stream1, maxDataPayload, attMtu = 512, BleLinkChannelSpec.ENCRYPTED_DATA)
    assertEquals(9, chunks1.size)
    chunks1.forEach { chunk ->
      lastOutcome = reassemblerData.onChunkReceived(chunk)
    }
    assertEquals(ChunkReassemblyOutcome.Complete(1, maxDataPayload), lastOutcome)

    // Max UNENCRYPTED_AUTH (2,060 B -> 148 chunks) & ENCRYPTED_CONTROL (2,088 B -> 150 chunks) at MTU 23
    val authReassembler = ChunkReassembler(BleLinkChannelSpec.UNENCRYPTED_AUTH) { nowMs }
    val maxAuthPayload = ByteArray(BleProtocolConstants.MAX_CONTROL_OUTER_FRAME_BYTES) { 0x33 }
    val authChunks = BlePacketFramer.chunkPayload(0, maxAuthPayload, attMtu = 23, BleLinkChannelSpec.UNENCRYPTED_AUTH)
    assertEquals(148, authChunks.size)
    authChunks.forEach { lastOutcome = authReassembler.onChunkReceived(it) }
    assertEquals(ChunkReassemblyOutcome.Complete(0, maxAuthPayload), lastOutcome)

    val ctrlReassembler = ChunkReassembler(BleLinkChannelSpec.ENCRYPTED_CONTROL) { nowMs }
    val maxCtrlPayload = ByteArray(BleProtocolConstants.MAX_ENCRYPTED_CONTROL_BYTES) { 0x44 }
    val ctrlChunks = BlePacketFramer.chunkPayload(0, maxCtrlPayload, attMtu = 23, BleLinkChannelSpec.ENCRYPTED_CONTROL)
    assertEquals(150, ctrlChunks.size)
    ctrlChunks.forEach { lastOutcome = ctrlReassembler.onChunkReceived(it) }
    assertEquals(ChunkReassemblyOutcome.Complete(0, maxCtrlPayload), lastOutcome)
  }

  @Test
  fun streamIdAllocator_andReassembler_enforceMonotonicNoReuseNoWraparound() {
    val allocator = BleStreamIdAllocator()
    for (expected in 0..BleProtocolConstants.MAX_STREAM_ID) {
      assertEquals(expected, allocator.allocateNext())
    }
    assertThrows(IllegalStateException::class.java) {
      allocator.allocateNext()
    }

    // Reassembler rejects non-zero initial streamId
    val reassembler = ChunkReassembler(BleLinkChannelSpec.ENCRYPTED_CONTROL)
    val badFirst = rawChunk(streamId = 1, chunkIndex = 0, totalChunks = 1, data = byteArrayOf(0x01))
    assertTrue(reassembler.onChunkReceived(badFirst) is ChunkReassemblyOutcome.Failed)

    // Complete stream 0, then skip 1 and complete 2, then reject reused/decreasing 2 or 1
    assertTrue(
      reassembler.onChunkReceived(rawChunk(0, 0, 1, byteArrayOf(0x10))) is ChunkReassemblyOutcome.Complete,
    )
    assertTrue(
      reassembler.onChunkReceived(rawChunk(2, 0, 1, byteArrayOf(0x20))) is ChunkReassemblyOutcome.Complete,
    )
    assertTrue(
      reassembler.onChunkReceived(rawChunk(0, 0, 1, byteArrayOf(0x30))) is ChunkReassemblyOutcome.Failed,
    )
    assertTrue(
      reassembler.onChunkReceived(rawChunk(1, 0, 1, byteArrayOf(0x40))) is ChunkReassemblyOutcome.Failed,
    )
    assertTrue(
      reassembler.onChunkReceived(rawChunk(2, 0, 1, byteArrayOf(0x50))) is ChunkReassemblyOutcome.Failed,
    )
  }

  @Test
  fun reassembler_handlesDuplicatesRejectsModifiedDuplicatesOutOfOrderAndCollisions() {
    val payload = ByteArray(40) { (it + 1).toByte() } // 3 chunks at MTU 23 (14, 14, 12)
    val chunks = BlePacketFramer.chunkPayload(0, payload, attMtu = 23, BleLinkChannelSpec.ENCRYPTED_DATA)
    assertEquals(3, chunks.size)

    // Identical duplicate retransmission of chunk 0 is ignored cleanly and stream completes
    val happyDupReassembler = ChunkReassembler(BleLinkChannelSpec.ENCRYPTED_DATA)
    assertEquals(ChunkReassemblyOutcome.Pending(0, 1, 3), happyDupReassembler.onChunkReceived(chunks[0]))
    assertEquals(ChunkReassemblyOutcome.DuplicateIgnored, happyDupReassembler.onChunkReceived(chunks[0]))
    assertEquals(ChunkReassemblyOutcome.Pending(0, 2, 3), happyDupReassembler.onChunkReceived(chunks[1]))
    assertEquals(ChunkReassemblyOutcome.DuplicateIgnored, happyDupReassembler.onChunkReceived(chunks[1]))
    val completed = happyDupReassembler.onChunkReceived(chunks[2]) as ChunkReassemblyOutcome.Complete
    assertArrayEquals(payload, completed.payloadBytes)

    // Modified duplicate chunk 0 aborts and wipes stream
    val modifiedDupReassembler = ChunkReassembler(BleLinkChannelSpec.ENCRYPTED_DATA)
    assertTrue(modifiedDupReassembler.onChunkReceived(chunks[0]) is ChunkReassemblyOutcome.Pending)
    val tampered = chunks[0].copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 0xFF).toByte() }
    assertTrue(modifiedDupReassembler.onChunkReceived(tampered) is ChunkReassemblyOutcome.Failed)

    // Out-of-order chunk (0 -> 2) fails
    val outOfOrderReassembler = ChunkReassembler(BleLinkChannelSpec.ENCRYPTED_DATA)
    assertTrue(outOfOrderReassembler.onChunkReceived(chunks[0]) is ChunkReassemblyOutcome.Pending)
    assertTrue(outOfOrderReassembler.onChunkReceived(chunks[2]) is ChunkReassemblyOutcome.Failed)

    // Mid-stream streamId collision aborts active stream
    val collisionReassembler = ChunkReassembler(BleLinkChannelSpec.ENCRYPTED_DATA)
    assertTrue(collisionReassembler.onChunkReceived(chunks[0]) is ChunkReassemblyOutcome.Pending)
    val colliding = rawChunk(streamId = 1, chunkIndex = 0, totalChunks = 1, data = byteArrayOf(0x7F))
    assertTrue(collisionReassembler.onChunkReceived(colliding) is ChunkReassemblyOutcome.Failed)
    // Stream 0 was aborted so stream 0 cannot be resumed or reused afterward
    assertTrue(collisionReassembler.onChunkReceived(chunks[1]) is ChunkReassemblyOutcome.Failed)
  }

  @Test
  fun reassembler_enforcesPreDecryptionSizeAndEmptyPayloadCaps() {
    // Reject empty chunk slice (header only, 6 bytes)
    val reassembler = ChunkReassembler(BleLinkChannelSpec.ENCRYPTED_DATA)
    assertTrue(
      reassembler.onChunkReceived(rawChunk(0, 0, 1, ByteArray(0))) is ChunkReassemblyOutcome.Failed,
    )

    // Reject cumulative bytes exceeding 4,136 (e.g., 296 chunks x 14 B = 4,144 B -> fails at final chunk)
    for (idx in 0 until 295) {
      val outcome = reassembler.onChunkReceived(rawChunk(0, idx, 296, ByteArray(14) { 0x11 }))
      assertTrue("Chunk $idx should remain Pending", outcome is ChunkReassemblyOutcome.Pending)
    }
    val overflowOutcome = reassembler.onChunkReceived(rawChunk(0, 295, 296, ByteArray(14) { 0x11 }))
    assertTrue(overflowOutcome is ChunkReassemblyOutcome.Failed)

    // Enforce channel-specific bounds for encoder as well
    assertThrows(IllegalArgumentException::class.java) {
      BlePacketFramer.chunkPayload(
        streamId = 0,
        payloadBytes = ByteArray(BleProtocolConstants.MAX_CONTROL_OUTER_FRAME_BYTES + 1),
        attMtu = 23,
        channelSpec = BleLinkChannelSpec.UNENCRYPTED_AUTH,
      )
    }
    assertThrows(IllegalArgumentException::class.java) {
      BlePacketFramer.chunkPayload(
        streamId = 0,
        payloadBytes = ByteArray(BleProtocolConstants.MAX_ENCRYPTED_CONTROL_BYTES + 1),
        attMtu = 23,
        channelSpec = BleLinkChannelSpec.ENCRYPTED_CONTROL,
      )
    }
    assertThrows(IllegalArgumentException::class.java) {
      BlePacketFramer.chunkPayload(
        streamId = 0,
        payloadBytes = ByteArray(BleProtocolConstants.MAX_ENCRYPTED_LINK_UNIT_BYTES + 1),
        attMtu = 23,
        channelSpec = BleLinkChannelSpec.ENCRYPTED_DATA,
      )
    }
  }

  @Test
  fun reassembler_enforcesIdleAndTotalFrameTimeoutsAndCleansState() {
    var clock = 10_000L
    val payload = ByteArray(40) { 0x22 }
    val chunks = BlePacketFramer.chunkPayload(0, payload, attMtu = 23, BleLinkChannelSpec.ENCRYPTED_DATA)

    // Idle timeout > 3,000 ms
    val idleReassembler = ChunkReassembler(BleLinkChannelSpec.ENCRYPTED_DATA) { clock }
    assertTrue(idleReassembler.onChunkReceived(chunks[0]) is ChunkReassemblyOutcome.Pending)
    clock += BleProtocolConstants.CHUNK_IDLE_TIMEOUT_MS
    assertNull(idleReassembler.checkTimeout())
    clock += 1L
    assertTrue(idleReassembler.checkTimeout() is ChunkReassemblyOutcome.Failed)
    assertTrue(idleReassembler.onChunkReceived(chunks[1]) is ChunkReassemblyOutcome.Failed)

    // Total frame timeout > 10,000 ms across active sub-idle chunks
    clock = 50_000L
    val slowChunks = BlePacketFramer.chunkPayload(0, ByteArray(100) { 0x55 }, attMtu = 23, BleLinkChannelSpec.ENCRYPTED_DATA)
    val totalReassembler = ChunkReassembler(BleLinkChannelSpec.ENCRYPTED_DATA) { clock }
    assertTrue(totalReassembler.onChunkReceived(slowChunks[0]) is ChunkReassemblyOutcome.Pending)
    // Step 2,500ms per chunk (< 3s idle) until > 10,000ms total
    for (idx in 1..4) {
      clock += 2_500L
      val res = totalReassembler.onChunkReceived(slowChunks[idx])
      assertTrue(res is ChunkReassemblyOutcome.Pending)
    }
    clock += 100L // elapsed total = 10,100 ms > 10,000 ms
    assertTrue(totalReassembler.onChunkReceived(slowChunks[5]) is ChunkReassemblyOutcome.Failed)
  }

  @Test
  fun mtu23Boundary_backwardStaleReplayAndMismatchedTotalChunks_behaveCorrectly() {
    val exactly14 = ByteArray(14) { (it + 1).toByte() }
    val chunks14 = BlePacketFramer.chunkPayload(0, exactly14, attMtu = 23, BleLinkChannelSpec.ENCRYPTED_DATA)
    assertEquals(1, chunks14.size)

    val exactly15 = ByteArray(15) { (it + 1).toByte() }
    val chunks15 = BlePacketFramer.chunkPayload(1, exactly15, attMtu = 23, BleLinkChannelSpec.ENCRYPTED_DATA)
    assertEquals(2, chunks15.size)

    // Backward stale chunk replay (0 -> 1 -> 0) fails
    val chunks3 = BlePacketFramer.chunkPayload(0, ByteArray(40) { 0x1A }, attMtu = 23, BleLinkChannelSpec.ENCRYPTED_DATA)
    assertEquals(3, chunks3.size)
    val staleReassembler = ChunkReassembler(BleLinkChannelSpec.ENCRYPTED_DATA)
    assertTrue(staleReassembler.onChunkReceived(chunks3[0]) is ChunkReassemblyOutcome.Pending)
    assertTrue(staleReassembler.onChunkReceived(chunks3[1]) is ChunkReassemblyOutcome.Pending)
    assertTrue(staleReassembler.onChunkReceived(chunks3[0]) is ChunkReassemblyOutcome.Failed)

    // Mismatched totalChunks mid-stream fails
    val mismatchReassembler = ChunkReassembler(BleLinkChannelSpec.ENCRYPTED_DATA)
    assertTrue(mismatchReassembler.onChunkReceived(chunks3[0]) is ChunkReassemblyOutcome.Pending)
    val mismatchedSecond = rawChunk(streamId = 0, chunkIndex = 1, totalChunks = 4, data = ByteArray(14) { 0x2B })
    assertTrue(mismatchReassembler.onChunkReceived(mismatchedSecond) is ChunkReassemblyOutcome.Failed)
  }

  @Test
  fun concurrentStreamIdAllocationReassemblyTimeoutAndReset_areThreadSafeAndPreventStaleReuse() {
    // 1. Concurrent stream ID allocation: 8 threads x 500 -> 4,000 unique IDs
    val allocator = BleStreamIdAllocator()
    val pool = Executors.newFixedThreadPool(8)
    val startGate = CountDownLatch(1)
    val doneGate = CountDownLatch(8)
    val allocated = Collections.synchronizedSet(HashSet<Int>(4_000))
    val failures = Collections.synchronizedList(mutableListOf<Throwable>())

    repeat(8) {
      pool.submit {
        try {
          startGate.await()
          repeat(500) {
            allocated.add(allocator.allocateNext())
          }
        } catch (t: Throwable) {
          failures.add(t)
        } finally {
          doneGate.countDown()
        }
      }
    }
    startGate.countDown()
    assertTrue(doneGate.await(15, TimeUnit.SECONDS))
    assertTrue("Unexpected allocation failures: $failures", failures.isEmpty())
    assertEquals(4_000, allocated.size)
    assertEquals(4_000, allocator.currentAllocatedCount())

    // 2. Concurrent reassembler chunks + checkTimeout + resetAndZero never throw/corrupt
    var nowMs = 1_000L
    val sharedReassembler = ChunkReassembler(BleLinkChannelSpec.ENCRYPTED_DATA) { nowMs }
    val sampleChunks = BlePacketFramer.chunkPayload(0, ByteArray(100) { 0x42 }, attMtu = 23, BleLinkChannelSpec.ENCRYPTED_DATA)
    val reasmGate = CountDownLatch(1)
    val reasmDone = CountDownLatch(6)
    val reasmErrors = Collections.synchronizedList(mutableListOf<Throwable>())

    repeat(4) { workerIdx ->
      pool.submit {
        try {
          reasmGate.await()
          sampleChunks.forEachIndexed { idx, chunk ->
            sharedReassembler.onChunkReceived(chunk)
            if (workerIdx % 2 == 0 && idx == 2) {
              sharedReassembler.checkTimeout()
            }
          }
        } catch (t: Throwable) {
          reasmErrors.add(t)
        } finally {
          reasmDone.countDown()
        }
      }
    }
    repeat(2) {
      pool.submit {
        try {
          reasmGate.await()
          repeat(10) {
            sharedReassembler.checkTimeout()
            sharedReassembler.resetAndZero()
          }
        } catch (t: Throwable) {
          reasmErrors.add(t)
        } finally {
          reasmDone.countDown()
        }
      }
    }
    reasmGate.countDown()
    assertTrue(reasmDone.await(15, TimeUnit.SECONDS))
    pool.shutdownNow()
    assertTrue("Unexpected concurrent reassembler failures: $reasmErrors", reasmErrors.isEmpty())

    // 3. Explicit mid-stream resetAndZero prevents stale streamId reuse
    val staleGuard = ChunkReassembler(BleLinkChannelSpec.ENCRYPTED_DATA)
    assertTrue(staleGuard.onChunkReceived(sampleChunks[0]) is ChunkReassemblyOutcome.Pending)
    staleGuard.resetAndZero()
    assertTrue(staleGuard.onChunkReceived(sampleChunks[0]) is ChunkReassemblyOutcome.Failed)
    assertTrue(staleGuard.onChunkReceived(sampleChunks[1]) is ChunkReassemblyOutcome.Failed)
  }

  private fun rawChunk(
    streamId: Int,
    chunkIndex: Int,
    totalChunks: Int,
    data: ByteArray,
  ): ByteArray {
    val out = ByteArray(BleProtocolConstants.CHUNK_HEADER_BYTES + data.size)
    ByteBuffer
      .wrap(out, 0, BleProtocolConstants.CHUNK_HEADER_BYTES)
      .order(ByteOrder.BIG_ENDIAN)
      .putShort((streamId and 0xFFFF).toShort())
      .putShort((chunkIndex and 0xFFFF).toShort())
      .putShort((totalChunks and 0xFFFF).toShort())
    System.arraycopy(data, 0, out, BleProtocolConstants.CHUNK_HEADER_BYTES, data.size)
    return out
  }
}
