package com.meshrescue.app.communication.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.ParcelUuid
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class BleAdvertiseRequest(
  val hasCritical: Boolean = false,
  val hasPendingRelay: Boolean = false,
  val isVerifiedResponder: Boolean = false,
  val hasInternetGateway: Boolean = false,
  val inventoryDigest32: Int = 0,
  val wifiDirectReady: Boolean = false,
  val powerTier: BleAdPowerTier = BleAdPowerTier.PASSIVE_STANDBY,
  val queueCountBucket: Int = 0,
) {
  init {
    require(queueCountBucket in 0..15) {
      "queueCountBucket must be in 0..15, was $queueCountBucket"
    }
  }
}

sealed interface BleAdvertiserState {
  data object Stopped : BleAdvertiserState

  data class Starting(
    val generation: Long,
    val ephemeralNodeTag: Int,
    val powerTier: BleAdPowerTier,
  ) : BleAdvertiserState

  data class Advertising(
    val generation: Long,
    val ephemeralNodeTag: Int,
    val powerTier: BleAdPowerTier,
    val serviceData: ByteArray,
  ) : BleAdvertiserState {
    override fun equals(other: Any?): Boolean {
      if (this === other) return true
      if (other !is Advertising) return false
      return generation == other.generation &&
        ephemeralNodeTag == other.ephemeralNodeTag &&
        powerTier == other.powerTier &&
        serviceData.contentEquals(other.serviceData)
    }

    override fun hashCode(): Int {
      var result = generation.hashCode()
      result = 31 * result + ephemeralNodeTag
      result = 31 * result + powerTier.hashCode()
      result = 31 * result + serviceData.contentHashCode()
      return result
    }
  }

  data class Unavailable(val reason: String) : BleAdvertiserState

  data class Failed(val errorCode: Int, val reason: String) : BleAdvertiserState
}

interface BleAdvertiserCallbacks {
  fun onStartSuccess(generation: Long)

  fun onStartFailure(generation: Long, errorCode: Int)
}

interface BleAdvertiserHandle {
  fun stop()
}

interface BleAdvertiserBackend {
  fun startAdvertising(
    generation: Long,
    powerTier: BleAdPowerTier,
    serviceData: ByteArray,
    callbacks: BleAdvertiserCallbacks,
  ): BleAdvertiserHandle?
}

fun interface BleTimerHandle {
  fun cancel()
}

interface BleRotationScheduler {
  fun schedule(delayMs: Long, task: Runnable): BleTimerHandle

  fun shutdown() {}
}

class ScheduledExecutorBleRotationScheduler : BleRotationScheduler {
  private val lock = Any()
  private var executor: ScheduledThreadPoolExecutor? = null
  private var isShutDown = false

  override fun schedule(
    delayMs: Long,
    task: Runnable,
  ): BleTimerHandle {
    val exec =
      synchronized(lock) {
        if (isShutDown) return BleTimerHandle {}
        executor
          ?: ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "meshrescue-ble-tag-rotator").apply { isDaemon = true }
          }.apply {
            removeOnCancelPolicy = true
          }.also { executor = it }
      }
    return try {
      val future = exec.schedule(task, delayMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
      BleTimerHandle { future.cancel(false) }
    } catch (_: RuntimeException) {
      BleTimerHandle {}
    }
  }

  override fun shutdown() {
    val toShutdown =
      synchronized(lock) {
        if (isShutDown) return
        isShutDown = true
        val current = executor
        executor = null
        current
      }
    toShutdown?.shutdownNow()
  }
}

/**
 * Android [android.bluetooth.le.BluetoothLeAdvertiser] backend producing exact 31-byte legacy
 * `0x21` MeshRescue advertisements (`setIncludeDeviceName(false)`, `setIncludeTxPowerLevel(false)`).
 */
class AndroidBleAdvertiserBackend(
  context: Context,
) : BleAdvertiserBackend {
  private val appContext = context.applicationContext

  @SuppressLint("MissingPermission")
  override fun startAdvertising(
    generation: Long,
    powerTier: BleAdPowerTier,
    serviceData: ByteArray,
    callbacks: BleAdvertiserCallbacks,
  ): BleAdvertiserHandle? {
    require(serviceData.size == BleProtocolConstants.ADV_SERVICE_DATA_BYTES) {
      "Service data must be exact ${BleProtocolConstants.ADV_SERVICE_DATA_BYTES} bytes"
    }
    val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    val advertiser =
      try {
        manager?.adapter?.bluetoothLeAdvertiser
      } catch (_: SecurityException) {
        null
      } ?: return null

    val settings = buildAdvertiseSettings(powerTier)
    val data = buildLegacyAdvertiseData(serviceData)
    val callback =
      object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
          callbacks.onStartSuccess(generation)
        }

        override fun onStartFailure(errorCode: Int) {
          callbacks.onStartFailure(generation, errorCode)
        }
      }

    return try {
      advertiser.startAdvertising(settings, data, callback)
      object : BleAdvertiserHandle {
        override fun stop() {
          try {
            advertiser.stopAdvertising(callback)
          } catch (_: SecurityException) {
            // Safe cleanup when permission was revoked while advertising.
          } catch (_: IllegalStateException) {
            // Safe cleanup when Bluetooth adapter was already turned off.
          }
        }
      }
    } catch (_: SecurityException) {
      null
    } catch (_: IllegalStateException) {
      null
    }
  }

  companion object {
    fun buildAdvertiseSettings(powerTier: BleAdPowerTier): AdvertiseSettings {
      val (mode, txPower) =
        when (powerTier) {
          BleAdPowerTier.PASSIVE_STANDBY ->
            AdvertiseSettings.ADVERTISE_MODE_LOW_POWER to AdvertiseSettings.ADVERTISE_TX_POWER_LOW
          BleAdPowerTier.BATTERY_SAVER ->
            AdvertiseSettings.ADVERTISE_MODE_LOW_POWER to AdvertiseSettings.ADVERTISE_TX_POWER_ULTRA_LOW
          BleAdPowerTier.ACTIVE_RELAY ->
            AdvertiseSettings.ADVERTISE_MODE_BALANCED to AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM
          BleAdPowerTier.SOS_BURST ->
            AdvertiseSettings.ADVERTISE_MODE_BALANCED to AdvertiseSettings.ADVERTISE_TX_POWER_HIGH
        }
      return AdvertiseSettings.Builder()
        .setAdvertiseMode(mode)
        .setTxPowerLevel(txPower)
        .setConnectable(true)
        .setTimeout(0)
        .build()
    }

    fun buildLegacyAdvertiseData(serviceData: ByteArray): AdvertiseData {
      require(serviceData.size == BleProtocolConstants.ADV_SERVICE_DATA_BYTES) {
        "Legacy 0x21 MeshRescue service data must be exact ${BleProtocolConstants.ADV_SERVICE_DATA_BYTES} bytes"
      }
      return AdvertiseData.Builder()
        .addServiceData(ParcelUuid(BleProtocolConstants.MESHRESCUE_SERVICE_UUID), serviceData.copyOf())
        .setIncludeDeviceName(false)
        .setIncludeTxPowerLevel(false)
        .build()
    }
  }
}

/**
 * Thread-safe, serialized controller managing legacy `0x21` MeshRescue BLE advertising.
 *
 * Enforces runtime permissions, capability checks, automatic 15-minute ephemeral tag rotation
 * scheduled for the remaining interval while advertising, duplicate-start suppression, stale
 * callback rejection via generation tokens, and safe cleanup on stop, failure, Bluetooth disable,
 * or shutdown.
 *
 * Lock safety:
 * - [systemStateProvider] MUST be non-blocking and lock-free (e.g., reading `StateFlow.value`) to
 *   avoid lock-order inversion with [BleSystemStateObserver].
 * - [stateLock] is a strict leaf lock protecting in-memory state and generation transitions only;
 *   neither [systemStateProvider], backend start/stop calls, scheduler calls, nor external failure
 *   listeners are invoked while holding [stateLock].
 * - [operationLock] serializes lifecycle operations (`startAdvertising`, `stopAdvertising`,
 *   rotations, `onSystemStateChanged`, `shutdown`) so OS backend start/stop calls never overlap.
 *
 * @param systemStateProvider Non-blocking, lock-free provider returning the latest [BleSystemState].
 */
class BleAdvertiserManager(
  private val systemStateProvider: () -> BleSystemState,
  private val backend: BleAdvertiserBackend,
  private val tagRotator: EphemeralNodeTagRotator = EphemeralNodeTagRotator(),
  private val onAdvertiseStartFailureChanged: (Int?) -> Unit = {},
  private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
  private val rotationScheduler: BleRotationScheduler = ScheduledExecutorBleRotationScheduler(),
) : AutoCloseable {
  private val operationLock = Any()
  private val stateLock = Any()

  private var isShutDown: Boolean = false
  private var currentGeneration: Long = 0L
  private var activeHandle: BleAdvertiserHandle? = null
  private var pendingRotationHandle: BleTimerHandle? = null
  private var lastStartedRequest: BleAdvertiseRequest? = null
  private var lastStartedTag: Int? = null
  private var lastEncodedServiceData: ByteArray? = null
  private var trackedTag: Int? = null
  private var trackedTagAssignedAtMs: Long? = null
  private var pendingDisableTagRotation: Boolean = false

  private val _state = MutableStateFlow<BleAdvertiserState>(BleAdvertiserState.Stopped)
  val state: StateFlow<BleAdvertiserState> = _state.asStateFlow()

  private val backendCallbacks =
    object : BleAdvertiserCallbacks {
      override fun onStartSuccess(generation: Long) {
        var shouldNotifyFailureClear = false
        var delayToScheduleMs: Long? = null
        synchronized(stateLock) {
          if (isShutDown || generation != currentGeneration) return
          if (_state.value !is BleAdvertiserState.Starting) return
          val tag = lastStartedTag ?: return
          val request = lastStartedRequest ?: return
          val bytes = lastEncodedServiceData ?: return
          _state.value =
            BleAdvertiserState.Advertising(
              generation = generation,
              ephemeralNodeTag = tag,
              powerTier = request.powerTier,
              serviceData = bytes.copyOf(),
            )
          delayToScheduleMs = remainingRotationDelayMsLocked(clockMs())
          shouldNotifyFailureClear = true
        }
        if (delayToScheduleMs != null) {
          armRotationTimerAfterStartSuccess(generation, delayToScheduleMs)
        }
        if (shouldNotifyFailureClear) {
          onAdvertiseStartFailureChanged(null)
        }
      }

      override fun onStartFailure(
        generation: Long,
        errorCode: Int,
      ) {
        var handleToStop: BleAdvertiserHandle? = null
        var timerToCancel: BleTimerHandle? = null
        var failed = false
        synchronized(stateLock) {
          if (generation != currentGeneration) return
          currentGeneration++
          handleToStop = activeHandle
          activeHandle = null
          timerToCancel = pendingRotationHandle
          pendingRotationHandle = null
          clearSessionTrackingLocked()
          _state.value = BleAdvertiserState.Failed(errorCode, advertiseErrorReason(errorCode))
          failed = true
        }
        safelyCancelTimer(timerToCancel)
        safelyStopHandle(handleToStop)
        if (failed) {
          onAdvertiseStartFailureChanged(errorCode)
        }
      }
    }

  fun startAdvertising(
    request: BleAdvertiseRequest,
    forceTagRotation: Boolean = false,
  ): Boolean {
    val sys = systemStateProvider()
    synchronized(operationLock) {
      return startAdvertisingSerialized(request, sys, forceTagRotation)
    }
  }

  /**
   * Checks whether [tagRotator] has crossed the 15-minute rotation interval; if so and
   * advertising is currently active, cleanly stops and restarts advertising with the new tag.
   */
  fun refreshIfTagRotated(): Boolean {
    val sys = systemStateProvider()
    synchronized(operationLock) {
      val restartParams =
        synchronized(stateLock) {
          if (isShutDown) return false
          val request = lastStartedRequest ?: return false
          val stateNow = _state.value
          if (stateNow !is BleAdvertiserState.Starting && stateNow !is BleAdvertiserState.Advertising) {
            return false
          }
          val now = clockMs()
          val latestTag = tagRotator.currentTag()
          val assignedAt = trackedTagAssignedAtMs ?: now
          val elapsed = (now - assignedAt).coerceAtLeast(0L)
          when {
            latestTag != lastStartedTag -> request to false
            elapsed >= BleProtocolConstants.EPHEMERAL_TAG_ROTATION_MS -> request to true
            else -> return false
          }
        }
      return startAdvertisingSerialized(restartParams.first, sys, forceTagRotation = restartParams.second)
    }
  }

  /**
   * Forces an immediate ephemeral node tag rotation (e.g., on equal-tag pre-auth collision) and
   * restarts advertising if active.
   */
  fun rotateTagAndRestart(): Boolean {
    val sys = systemStateProvider()
    synchronized(operationLock) {
      val activeRequest =
        synchronized(stateLock) {
          if (isShutDown) return false
          val request = lastStartedRequest
          val stateNow = _state.value
          val isActive = stateNow is BleAdvertiserState.Starting || stateNow is BleAdvertiserState.Advertising
          if (!isActive || request == null) {
            val rotated = tagRotator.rotateNow()
            trackedTag = rotated
            trackedTagAssignedAtMs = clockMs()
            return false
          }
          request
        }
      return startAdvertisingSerialized(activeRequest, sys, forceTagRotation = true)
    }
  }

  fun onSystemStateChanged(systemState: BleSystemState) {
    synchronized(operationLock) {
      var handleToStop: BleAdvertiserHandle? = null
      var timerToCancel: BleTimerHandle? = null
      synchronized(stateLock) {
        if (isShutDown) return
        val bluetoothDisabled =
          !systemState.isBluetoothEnabled ||
            systemState.adapterState == BleAdapterState.OFF ||
            systemState.adapterState == BleAdapterState.TURNING_OFF
        val permissionOrHardwareLost =
          !systemState.permissionStatus.canAdvertise || !systemState.capabilityStatus.hasBleFeature

        if (bluetoothDisabled || permissionOrHardwareLost) {
          val wasRunningOrStarting =
            activeHandle != null ||
              _state.value is BleAdvertiserState.Starting ||
              _state.value is BleAdvertiserState.Advertising
          currentGeneration++
          handleToStop = activeHandle
          activeHandle = null
          timerToCancel = pendingRotationHandle
          pendingRotationHandle = null
          clearSessionTrackingLocked()

          // Rotate once when transitioning from enabled/active to disabled, not on repeated OFF signals.
          if (bluetoothDisabled && pendingDisableTagRotation) {
            pendingDisableTagRotation = false
            val rotated = tagRotator.rotateNow()
            trackedTag = rotated
            trackedTagAssignedAtMs = clockMs()
          }

          if (wasRunningOrStarting ||
            _state.value is BleAdvertiserState.Failed ||
            _state.value is BleAdvertiserState.Unavailable
          ) {
            _state.value = BleAdvertiserState.Unavailable(unavailableReason(systemState))
          }
        } else {
          pendingDisableTagRotation = true
        }
      }
      safelyCancelTimer(timerToCancel)
      safelyStopHandle(handleToStop)
    }
  }

  fun stopAdvertising() {
    synchronized(operationLock) {
      var handleToStop: BleAdvertiserHandle?
      var timerToCancel: BleTimerHandle?
      synchronized(stateLock) {
        currentGeneration++
        handleToStop = activeHandle
        activeHandle = null
        timerToCancel = pendingRotationHandle
        pendingRotationHandle = null
        clearSessionTrackingLocked()
        if (!isShutDown) {
          _state.value = BleAdvertiserState.Stopped
        }
      }
      safelyCancelTimer(timerToCancel)
      safelyStopHandle(handleToStop)
    }
  }

  fun shutdown() {
    synchronized(operationLock) {
      var handleToStop: BleAdvertiserHandle?
      var timerToCancel: BleTimerHandle?
      synchronized(stateLock) {
        if (isShutDown) return
        isShutDown = true
        currentGeneration++
        handleToStop = activeHandle
        activeHandle = null
        timerToCancel = pendingRotationHandle
        pendingRotationHandle = null
        clearSessionTrackingLocked()
        _state.value = BleAdvertiserState.Stopped
      }
      safelyCancelTimer(timerToCancel)
      safelyStopHandle(handleToStop)
      try {
        rotationScheduler.shutdown()
      } catch (_: Exception) {
        // Ignore scheduler teardown exceptions during shutdown.
      }
    }
  }

  override fun close() {
    shutdown()
  }

  private fun startAdvertisingSerialized(
    request: BleAdvertiseRequest,
    sys: BleSystemState,
    forceTagRotation: Boolean,
  ): Boolean {
    var previousHandleToStop: BleAdvertiserHandle? = null
    var previousTimerToCancel: BleTimerHandle? = null
    val prep =
      synchronized(stateLock) {
        if (isShutDown) return false
        if (!canAttemptAdvertising(sys)) {
          currentGeneration++
          previousHandleToStop = activeHandle
          activeHandle = null
          previousTimerToCancel = pendingRotationHandle
          pendingRotationHandle = null
          clearSessionTrackingLocked()
          _state.value = BleAdvertiserState.Unavailable(unavailableReason(sys))
          null
        } else {
          val now = clockMs()
          val tag = resolveTagForStartLocked(forceRotation = forceTagRotation, nowMs = now)
          val currentState = _state.value
          val alreadyActiveSame =
            !forceTagRotation &&
              activeHandle != null &&
              lastStartedRequest == request &&
              lastStartedTag == tag &&
              (currentState is BleAdvertiserState.Starting || currentState is BleAdvertiserState.Advertising)
          if (alreadyActiveSame) {
            return true
          }

          previousHandleToStop = activeHandle
          activeHandle = null
          previousTimerToCancel = pendingRotationHandle
          pendingRotationHandle = null

          val gen = ++currentGeneration
          val encoded =
            BleAdvertisementCodec.encodeServiceData(
              BleAdvertisementPayload(
                protocolVersion = BleProtocolConstants.PROTOCOL_VERSION_1,
                hasCritical = request.hasCritical,
                hasPendingRelay = request.hasPendingRelay,
                isVerifiedResponder = request.isVerifiedResponder,
                hasInternetGateway = request.hasInternetGateway,
                ephemeralNodeTag = tag,
                inventoryDigest32 = request.inventoryDigest32,
                wifiDirectReady = request.wifiDirectReady,
                powerTier = request.powerTier,
                queueCountBucket = request.queueCountBucket,
              ),
            )

          lastStartedRequest = request
          lastStartedTag = tag
          lastEncodedServiceData = encoded
          pendingDisableTagRotation = true
          _state.value = BleAdvertiserState.Starting(gen, tag, request.powerTier)
          StartPrep(
            generation = gen,
            encoded = encoded,
            hadPreviousFailure = sys.advertiseStartFailureCode != null,
          )
        }
      }

    safelyCancelTimer(previousTimerToCancel)
    safelyStopHandle(previousHandleToStop)
    if (prep == null) {
      return false
    }

    val abortedBeforeBackend =
      synchronized(stateLock) {
        isShutDown || prep.generation != currentGeneration || _state.value !is BleAdvertiserState.Starting
      }
    if (abortedBeforeBackend) {
      return false
    }

    val handle =
      try {
        backend.startAdvertising(prep.generation, request.powerTier, prep.encoded, backendCallbacks)
      } catch (_: Exception) {
        null
      }

    if (handle == null) {
      synchronized(stateLock) {
        if (!isShutDown && prep.generation == currentGeneration && _state.value is BleAdvertiserState.Starting) {
          currentGeneration++
          clearSessionTrackingLocked()
          _state.value = BleAdvertiserState.Unavailable("BluetoothLeAdvertiser unavailable or denied")
        }
      }
      return false
    }

    var orphanedHandle: BleAdvertiserHandle? = null
    val startedSuccessfully =
      synchronized(stateLock) {
        val currentState = _state.value
        val validGeneration =
          !isShutDown &&
            prep.generation == currentGeneration &&
            (currentState is BleAdvertiserState.Starting || currentState is BleAdvertiserState.Advertising)
        if (validGeneration) {
          activeHandle = handle
          true
        } else {
          orphanedHandle = handle
          false
        }
      }

    if (orphanedHandle != null) {
      safelyStopHandle(orphanedHandle)
      return false
    }

    if (prep.hadPreviousFailure) {
      onAdvertiseStartFailureChanged(null)
    }
    return startedSuccessfully
  }

  private fun armRotationTimerAfterStartSuccess(
    generation: Long,
    delayMs: Long,
  ) {
    val scheduledHandle =
      try {
        rotationScheduler.schedule(
          delayMs = delayMs,
          task = Runnable { performScheduledRotation(generation) },
        )
      } catch (_: Exception) {
        return
      }

    var supersededHandle: BleTimerHandle? = null
    var obsoleteNewHandle: BleTimerHandle? = null
    synchronized(stateLock) {
      if (!isShutDown && generation == currentGeneration && _state.value is BleAdvertiserState.Advertising) {
        supersededHandle = pendingRotationHandle
        pendingRotationHandle = scheduledHandle
      } else {
        obsoleteNewHandle = scheduledHandle
      }
    }
    safelyCancelTimer(supersededHandle)
    safelyCancelTimer(obsoleteNewHandle)
  }

  private fun performScheduledRotation(expectedGeneration: Long) {
    val sys = systemStateProvider()
    synchronized(operationLock) {
      val requestToRestart =
        synchronized(stateLock) {
          if (isShutDown || expectedGeneration != currentGeneration) return
          if (_state.value !is BleAdvertiserState.Advertising) return
          lastStartedRequest
        } ?: return

      startAdvertisingSerialized(
        request = requestToRestart,
        sys = sys,
        forceTagRotation = true,
      )
    }
  }

  private fun resolveTagForStartLocked(
    forceRotation: Boolean,
    nowMs: Long,
  ): Int {
    if (forceRotation) {
      val rotated = tagRotator.rotateNow()
      trackedTag = rotated
      trackedTagAssignedAtMs = nowMs
      return rotated
    }
    val current = tagRotator.currentTag()
    val assignedAt = trackedTagAssignedAtMs
    if (trackedTag != current || assignedAt == null) {
      trackedTag = current
      trackedTagAssignedAtMs = nowMs
    }
    return current
  }

  private fun remainingRotationDelayMsLocked(nowMs: Long): Long {
    val assignedAt = trackedTagAssignedAtMs ?: nowMs
    val elapsed = (nowMs - assignedAt).coerceAtLeast(0L)
    val remaining = BleProtocolConstants.EPHEMERAL_TAG_ROTATION_MS - elapsed
    return remaining.coerceAtLeast(1L)
  }

  private fun canAttemptAdvertising(sys: BleSystemState): Boolean {
    if (!sys.isBluetoothEnabled) return false
    if (!sys.permissionStatus.canAdvertise) return false
    val cap = sys.capabilityStatus
    if (!cap.hasBleFeature || !cap.hasBluetoothAdapter || !cap.isBluetoothEnabled) return false
    return cap.advertisingSupported || sys.advertiseStartFailureCode != null
  }

  private fun unavailableReason(sys: BleSystemState): String =
    when {
      !sys.isBluetoothEnabled -> "Bluetooth adapter is not enabled"
      !sys.permissionStatus.canAdvertise -> "Missing BLE advertise runtime permission"
      !sys.capabilityStatus.hasBleFeature -> "Device lacks BLE hardware feature"
      else -> "BLE advertising unavailable on this device"
    }

  private fun safelyCancelTimer(handle: BleTimerHandle?) {
    if (handle == null) return
    try {
      handle.cancel()
    } catch (_: Exception) {
      // Never propagate timer cancellation exceptions.
    }
  }

  private fun safelyStopHandle(handle: BleAdvertiserHandle?) {
    if (handle == null) return
    try {
      handle.stop()
    } catch (_: Exception) {
      // Never propagate platform cleanup exceptions.
    }
  }

  private fun clearSessionTrackingLocked() {
    lastStartedRequest = null
    lastStartedTag = null
    lastEncodedServiceData = null
  }

  private data class StartPrep(
    val generation: Long,
    val encoded: ByteArray,
    val hadPreviousFailure: Boolean,
  )

  companion object {
    fun advertiseErrorReason(errorCode: Int): String =
      when (errorCode) {
        AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE -> "ADVERTISE_FAILED_DATA_TOO_LARGE"
        AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "ADVERTISE_FAILED_TOO_MANY_ADVERTISERS"
        AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED -> "ADVERTISE_FAILED_ALREADY_STARTED"
        AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR -> "ADVERTISE_FAILED_INTERNAL_ERROR"
        AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "ADVERTISE_FAILED_FEATURE_UNSUPPORTED"
        else -> "ADVERTISE_FAILED_$errorCode"
      }
  }
}
