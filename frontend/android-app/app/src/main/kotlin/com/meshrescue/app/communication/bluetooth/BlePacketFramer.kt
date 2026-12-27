package com.meshrescue.app.communication.bluetooth

import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class BleLinkChannelSpec(
  val maxReassembledBytes: Int,
  val maxChunksAllowed: Int,
) {
  UNENCRYPTED_AUTH(
    maxReassembledBytes = BleProtocolConstants.MAX_CONTROL_OUTER_FRAME_BYTES, // 2,060
    maxChunksAllowed = BleProtocolConstants.MAX_CHUNKS_UNENCRYPTED_AUTH, // 148
  ),
  ENCRYPTED_CONTROL(
    maxReassembledBytes = BleProtocolConstants.MAX_ENCRYPTED_CONTROL_BYTES, // 2,088
    maxChunksAllowed = BleProtocolConstants.MAX_CHUNKS_ENCRYPTED_CONTROL, // 150
  ),
  ENCRYPTED_DATA(
    maxReassembledBytes = BleProtocolConstants.MAX_ENCRYPTED_LINK_UNIT_BYTES, // 4,136
    maxChunksAllowed = BleProtocolConstants.MAX_CHUNKS_ENCRYPTED_DATA, // 296
  ),
}

sealed interface ChunkReassemblyOutcome {
  data class Pending(
    val streamId: Int,
    val receivedChunks: Int,
    val totalChunks: Int,
  ) : ChunkReassemblyOutcome

  data object DuplicateIgnored : ChunkReassemblyOutcome

  data class Complete(
    val streamId: Int,
    val payloadBytes: ByteArray,
  ) : ChunkReassemblyOutcome {
    override fun equals(other: Any?): Boolean {
      if (this === other) return true
      if (other !is Complete) return false
      return streamId == other.streamId && payloadBytes.contentEquals(other.payloadBytes)
    }

    override fun hashCode(): Int = 31 * streamId + payloadBytes.contentHashCode()
  }

  data class Failed(
    val reason: String,
    val shouldDisconnect: Boolean = true,
  ) : ChunkReassemblyOutcome
}

/**
 * Monotonic ATT stream ID allocator (`0..65_535`) with no reuse and no wraparound.
 */
class BleStreamIdAllocator {
  private val lock = Any()
  private var nextStreamId: Int = 0

  fun allocateNext(): Int =
    synchronized(lock) {
      check(nextStreamId <= BleProtocolConstants.MAX_STREAM_ID) {
        "BLE ATT streamId space exhausted (max=${BleProtocolConstants.MAX_STREAM_ID}); re-key session"
      }
      nextStreamId++
    }

  fun currentAllocatedCount(): Int = synchronized(lock) { nextStreamId }
}

/**
 * ATT chunking helpers enforcing `attMtu >= 23` (`ATT_MIN_MTU`) and per-channel frame bounds.
 */
object BlePacketFramer {

  fun maxChunkDataBytes(attMtu: Int): Int {
    require(attMtu in BleProtocolConstants.ATT_MIN_MTU..BleProtocolConstants.ATT_PREFERRED_MTU) {
      "ATT MTU $attMtu out of valid range (${BleProtocolConstants.ATT_MIN_MTU}..${BleProtocolConstants.ATT_PREFERRED_MTU})"
    }
    return attMtu - BleProtocolConstants.ATT_HEADER_OVERHEAD_BYTES - BleProtocolConstants.CHUNK_HEADER_BYTES
  }

  fun chunkPayload(
    streamId: Int,
    payloadBytes: ByteArray,
    attMtu: Int,
    channelSpec: BleLinkChannelSpec,
  ): List<ByteArray> {
    require(streamId in 0..BleProtocolConstants.MAX_STREAM_ID) {
      "streamId out of uint16 range: $streamId"
    }
    require(payloadBytes.isNotEmpty() && payloadBytes.size <= channelSpec.maxReassembledBytes) {
      "Link unit size ${payloadBytes.size} out of bounds for $channelSpec (1..${channelSpec.maxReassembledBytes})"
    }

    val chunkDataCap = maxChunkDataBytes(attMtu)
    val totalChunks = (payloadBytes.size + chunkDataCap - 1) / chunkDataCap
    require(totalChunks in 1..channelSpec.maxChunksAllowed) {
      "totalChunks $totalChunks exceeds limit ${channelSpec.maxChunksAllowed} for $channelSpec"
    }

    val chunks = ArrayList<ByteArray>(totalChunks)
    var offset = 0
    for (chunkIndex in 0 until totalChunks) {
      val sliceLen = minOf(chunkDataCap, payloadBytes.size - offset)
      val chunk = ByteArray(BleProtocolConstants.CHUNK_HEADER_BYTES + sliceLen)
      ByteBuffer
        .wrap(chunk, 0, BleProtocolConstants.CHUNK_HEADER_BYTES)
        .order(ByteOrder.BIG_ENDIAN)
        .putShort((streamId and 0xFFFF).toShort())
        .putShort((chunkIndex and 0xFFFF).toShort())
        .putShort((totalChunks and 0xFFFF).toShort())
      System.arraycopy(payloadBytes, offset, chunk, BleProtocolConstants.CHUNK_HEADER_BYTES, sliceLen)
      chunks.add(chunk)
      offset += sliceLen
    }
    return chunks
  }
}

/**
 * Stateful, single-direction ATT chunk reassembler enforcing:
 * - pre-decryption byte/chunk caps (`totalChunks <= maxChunksAllowed`, bytes <= `maxReassembledBytes`)
 * - strictly monotonic `streamId` starting at `0` with zero reuse or wraparound
 * - single in-flight stream (`streamId` collision aborts and wipes buffers)
 * - safe deduplication of identical consecutive retransmissions vs tamper rejection
 * - 3s inter-chunk idle and 10s total frame lifetime cleanup with explicit buffer zeroing
 */
class ChunkReassembler(
  private val channelSpec: BleLinkChannelSpec,
  private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
  private val lock = Any()
  private var lastFinishedStreamId: Int = -1
  private var activeStreamId: Int = -1
  private var expectedTotalChunks: Int = 0
  private var nextExpectedChunkIndex: Int = 0
  private var reassemblyBuffer: ByteArray? = null
  private var writtenBytes: Int = 0
  private var previousChunkSlice: ByteArray? = null
  private var streamStartedAtMs: Long = 0L
  private var lastChunkAtMs: Long = 0L

  fun onChunkReceived(chunkBytes: ByteArray): ChunkReassemblyOutcome =
    synchronized(lock) {
      onChunkReceivedLocked(chunkBytes)
    }

  fun checkTimeout(): ChunkReassemblyOutcome.Failed? =
    synchronized(lock) {
      checkTimeoutAt(clockMs())
    }

  fun resetAndZero() =
    synchronized(lock) {
      resetAndZeroLocked()
    }

  private fun onChunkReceivedLocked(chunkBytes: ByteArray): ChunkReassemblyOutcome {
    val nowMs = clockMs()
    checkTimeoutAt(nowMs)?.let { return it }

    val header =
      try {
        BleProtocolCodec.parseChunkHeader(chunkBytes, maxChunksAllowed = channelSpec.maxChunksAllowed)
      } catch (e: IllegalArgumentException) {
        abortActiveStream()
        return ChunkReassemblyOutcome.Failed(e.message ?: "Invalid ATT chunk header")
      }

    val chunkDataLen = chunkBytes.size - BleProtocolConstants.CHUNK_HEADER_BYTES
    val maxSingleChunkData = BlePacketFramer.maxChunkDataBytes(BleProtocolConstants.ATT_PREFERRED_MTU)
    if (chunkDataLen <= 0 || chunkDataLen > maxSingleChunkData) {
      abortActiveStream()
      return ChunkReassemblyOutcome.Failed("ATT chunk payload length out of bounds: $chunkDataLen")
    }

    if (activeStreamId == -1) {
      val expectedFirstOrHigher =
        if (lastFinishedStreamId == -1) {
          header.streamId == 0
        } else {
          header.streamId > lastFinishedStreamId
        }
      if (!expectedFirstOrHigher) {
        return ChunkReassemblyOutcome.Failed(
          "Invalid, reused, or non-monotonic streamId ${header.streamId} (lastFinished=$lastFinishedStreamId)",
        )
      }
      if (header.chunkIndex != 0) {
        return ChunkReassemblyOutcome.Failed(
          "Expected initial chunkIndex 0 for stream ${header.streamId}, got ${header.chunkIndex}",
        )
      }
      if (chunkDataLen > channelSpec.maxReassembledBytes) {
        lastFinishedStreamId = maxOf(lastFinishedStreamId, header.streamId)
        return ChunkReassemblyOutcome.Failed(
          "Chunk payload $chunkDataLen exceeds ${channelSpec.maxReassembledBytes} byte cap",
        )
      }

      activeStreamId = header.streamId
      expectedTotalChunks = header.totalChunks
      nextExpectedChunkIndex = 0
      writtenBytes = 0
      reassemblyBuffer = ByteArray(channelSpec.maxReassembledBytes)
      streamStartedAtMs = nowMs
      lastChunkAtMs = nowMs
    } else {
      if (header.streamId != activeStreamId) {
        abortActiveStream()
        return ChunkReassemblyOutcome.Failed(
          "Stream ID collision: expected $activeStreamId, received ${header.streamId}",
        )
      }
      if (header.totalChunks != expectedTotalChunks) {
        abortActiveStream()
        return ChunkReassemblyOutcome.Failed(
          "Mismatched totalChunks ${header.totalChunks} (expected $expectedTotalChunks) for stream $activeStreamId",
        )
      }

      if (header.chunkIndex == nextExpectedChunkIndex - 1) {
        val prev = previousChunkSlice
        val currentSlice = chunkBytes.copyOfRange(BleProtocolConstants.CHUNK_HEADER_BYTES, chunkBytes.size)
        val matchesPrev = prev != null && prev.contentEquals(currentSlice)
        currentSlice.fill(0)
        return if (matchesPrev) {
          ChunkReassemblyOutcome.DuplicateIgnored
        } else {
          abortActiveStream()
          ChunkReassemblyOutcome.Failed(
            "Conflicting duplicate chunk ${header.chunkIndex} on stream $activeStreamId",
          )
        }
      }

      if (header.chunkIndex != nextExpectedChunkIndex) {
        abortActiveStream()
        return ChunkReassemblyOutcome.Failed(
          "Out-of-order chunk ${header.chunkIndex} (expected $nextExpectedChunkIndex) on stream $activeStreamId",
        )
      }
    }

    val buffer = reassemblyBuffer
    if (buffer == null || writtenBytes + chunkDataLen > channelSpec.maxReassembledBytes) {
      abortActiveStream()
      return ChunkReassemblyOutcome.Failed(
        "Cumulative reassembled bytes (${writtenBytes + chunkDataLen}) exceed ${channelSpec.maxReassembledBytes} limit",
      )
    }

    System.arraycopy(chunkBytes, BleProtocolConstants.CHUNK_HEADER_BYTES, buffer, writtenBytes, chunkDataLen)
    writtenBytes += chunkDataLen
    previousChunkSlice?.fill(0)
    previousChunkSlice = chunkBytes.copyOfRange(BleProtocolConstants.CHUNK_HEADER_BYTES, chunkBytes.size)
    nextExpectedChunkIndex++
    lastChunkAtMs = nowMs

    return if (nextExpectedChunkIndex == expectedTotalChunks) {
      val completedStreamId = activeStreamId
      val result = buffer.copyOfRange(0, writtenBytes)
      lastFinishedStreamId = maxOf(lastFinishedStreamId, completedStreamId)
      resetAndZeroLocked()
      ChunkReassemblyOutcome.Complete(completedStreamId, result)
    } else {
      ChunkReassemblyOutcome.Pending(
        streamId = activeStreamId,
        receivedChunks = nextExpectedChunkIndex,
        totalChunks = expectedTotalChunks,
      )
    }
  }

  private fun resetAndZeroLocked() {
    if (activeStreamId != -1) {
      lastFinishedStreamId = maxOf(lastFinishedStreamId, activeStreamId)
    }
    reassemblyBuffer?.fill(0)
    reassemblyBuffer = null
    previousChunkSlice?.fill(0)
    previousChunkSlice = null
    activeStreamId = -1
    expectedTotalChunks = 0
    nextExpectedChunkIndex = 0
    writtenBytes = 0
    streamStartedAtMs = 0L
    lastChunkAtMs = 0L
  }

  private fun checkTimeoutAt(nowMs: Long): ChunkReassemblyOutcome.Failed? {
    if (activeStreamId == -1) return null
    val idleElapsed = nowMs - lastChunkAtMs
    val totalElapsed = nowMs - streamStartedAtMs
    if (idleElapsed > BleProtocolConstants.CHUNK_IDLE_TIMEOUT_MS ||
      totalElapsed > BleProtocolConstants.FRAME_REASSEMBLY_TIMEOUT_MS
    ) {
      abortActiveStream()
      return ChunkReassemblyOutcome.Failed(
        "BLE chunk reassembly timed out (idle=${idleElapsed}ms, total=${totalElapsed}ms)",
      )
    }
    return null
  }

  private fun abortActiveStream() {
    if (activeStreamId != -1) {
      lastFinishedStreamId = maxOf(lastFinishedStreamId, activeStreamId)
    }
    resetAndZeroLocked()
  }
}
