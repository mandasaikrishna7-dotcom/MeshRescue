package com.meshrescue.app.communication.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import com.meshrescue.app.communication.discovery.PeerDiscoveryManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class BleScanMode {
  LOW_POWER,
  BALANCED,
  LOW_LATENCY,
}

data class BleRawScanSighting(
  val peerAddress: String?,
  val rssi: Int,
  val serviceData: ByteArray?,
) {
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is BleRawScanSighting) return false
    val bytesEqual =
      when {
        serviceData == null && other.serviceData == null -> true
        serviceData != null && other.serviceData != null -> serviceData.contentEquals(other.serviceData)
        else -> false
      }
    return peerAddress == other.peerAddress && rssi == other.rssi && bytesEqual
  }

  override fun hashCode(): Int {
    var result = peerAddress?.hashCode() ?: 0
    result = 31 * result + rssi
    result = 31 * result + (serviceData?.contentHashCode() ?: 0)
    return result
  }
}

sealed interface BleScannerState {
  data object Stopped : BleScannerState

  data class Scanning(
    val generation: Long,
    val scanMode: BleScanMode,
  ) : BleScannerState

  data class Throttled(val retryAfterMs: Long) : BleScannerState

  data class Unavailable(val reason: String) : BleScannerState

  data class Failed(val errorCode: Int, val reason: String) : BleScannerState
}

interface BleScannerCallbacks {
  fun onScanSighting(generation: Long, sighting: BleRawScanSighting)

  fun onScanFailed(generation: Long, errorCode: Int)
}

interface BleScannerHandle {
  fun stop()
}

interface BleScannerBackend {
  fun startScan(
    generation: Long,
    scanMode: BleScanMode,
    callbacks: BleScannerCallbacks,
  ): BleScannerHandle?
}

/**
 * Android [android.bluetooth.le.BluetoothLeScanner] backend filtering for MeshRescue `0x21`
 * Service Data with `MESHRESCUE_SERVICE_UUID` and `protocolVersion = 1` nibble mask `0xF0`.
 */
class AndroidBleScannerBackend(
  context: Context,
) : BleScannerBackend {
  private val appContext = context.applicationContext

  @SuppressLint("MissingPermission")
  override fun startScan(
    generation: Long,
    scanMode: BleScanMode,
    callbacks: BleScannerCallbacks,
  ): BleScannerHandle? {
    val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    val scanner =
      try {
        manager?.adapter?.bluetoothLeScanner
      } catch (_: SecurityException) {
        null
      } ?: return null

    val filters = listOf(buildMeshRescueScanFilter())
    val settings = buildScanSettings(scanMode)
    val callback =
      object : ScanCallback() {
        override fun onScanResult(
          callbackType: Int,
          result: ScanResult?,
        ) {
          if (result == null) return
          callbacks.onScanSighting(generation, extractSighting(result))
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>?) {
          if (results.isNullOrEmpty()) return
          for (result in results) {
            callbacks.onScanSighting(generation, extractSighting(result))
          }
        }

        override fun onScanFailed(errorCode: Int) {
          callbacks.onScanFailed(generation, errorCode)
        }
      }

    return try {
      scanner.startScan(filters, settings, callback)
      object : BleScannerHandle {
        override fun stop() {
          try {
            scanner.stopScan(callback)
          } catch (_: SecurityException) {
            // Safe cleanup when scan permission was revoked.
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
    fun buildMeshRescueScanFilter(): ScanFilter =
      ScanFilter.Builder()
        .setServiceData(
          ParcelUuid(BleProtocolConstants.MESHRESCUE_SERVICE_UUID),
          byteArrayOf(BleProtocolConstants.ADV_VERSION_1_PREFIX.toByte()),
          byteArrayOf(BleProtocolConstants.ADV_VERSION_NIBBLE_MASK.toByte()),
        )
        .build()

    fun buildScanSettings(scanMode: BleScanMode): ScanSettings {
      val androidMode =
        when (scanMode) {
          BleScanMode.LOW_POWER -> ScanSettings.SCAN_MODE_LOW_POWER
          BleScanMode.BALANCED -> ScanSettings.SCAN_MODE_BALANCED
          BleScanMode.LOW_LATENCY -> ScanSettings.SCAN_MODE_LOW_LATENCY
        }
      return ScanSettings.Builder()
        .setScanMode(androidMode)
        .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
        .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
        .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
        .setReportDelay(0L)
        .build()
    }

    private fun extractSighting(result: ScanResult): BleRawScanSighting =
      BleRawScanSighting(
        peerAddress = result.device?.address,
        rssi = result.rssi,
        serviceData = result.scanRecord?.getServiceData(ParcelUuid(BleProtocolConstants.MESHRESCUE_SERVICE_UUID)),
      )
  }
}

/**
 * Thread-safe, serialized controller managing filtered MeshRescue BLE scanning across API 24–36.
 *
 * Enforces runtime permissions (including API 24–30 Location Mode), Central hardware capability,
 * [BleScanRateLimiter] 5-starts/30s throttling with rollback on synchronous start failure,
 * duplicate scan suppression, stale callback rejection via generation tokens, and strict
 * [BleAdvertisementCodec] validation before forwarding sightings to [PeerDiscoveryManager].
 *
 * Lock safety:
 * - [systemStateProvider] MUST be non-blocking and lock-free (e.g., reading `StateFlow.value`) to
 *   avoid lock-order inversion with [BleSystemStateObserver].
 * - [stateLock] is a strict leaf lock protecting in-memory state and generation transitions only;
 *   neither [systemStateProvider], backend start/stop calls, nor [PeerDiscoveryManager] updates are
 *   invoked while holding [stateLock].
 * - [operationLock] serializes lifecycle calls (`startScanning`, `stopScanning`,
 *   `onSystemStateChanged`) so backend start/stop operations never overlap.
 *
 * @param systemStateProvider Non-blocking, lock-free provider returning the latest [BleSystemState].
 */
class BleScannerManager(
  private val systemStateProvider: () -> BleSystemState,
  private val backend: BleScannerBackend,
  private val rateLimiter: BleScanRateLimiter,
  private val peerDiscoveryManager: PeerDiscoveryManager,
) {
  private val operationLock = Any()
  private val stateLock = Any()

  private var currentGeneration: Long = 0L
  private var activeHandle: BleScannerHandle? = null
  private var activeScanMode: BleScanMode? = null

  private val _state = MutableStateFlow<BleScannerState>(BleScannerState.Stopped)
  val state: StateFlow<BleScannerState> = _state.asStateFlow()

  private val backendCallbacks =
    object : BleScannerCallbacks {
      override fun onScanSighting(
        generation: Long,
        sighting: BleRawScanSighting,
      ) {
        val isActiveGeneration =
          synchronized(stateLock) {
            generation == currentGeneration && _state.value is BleScannerState.Scanning
          }
        if (!isActiveGeneration) return

        val address = sighting.peerAddress
        val serviceData = sighting.serviceData
        if (address.isNullOrBlank() || serviceData == null) return

        // Strictly parses via BleAdvertisementCodec and never grants authenticated trust/identity.
        peerDiscoveryManager.onRawServiceDataSeen(
          peerAddress = address,
          rssi = sighting.rssi,
          serviceData = serviceData,
        )
      }

      override fun onScanFailed(
        generation: Long,
        errorCode: Int,
      ) {
        var handleToStop: BleScannerHandle? = null
        synchronized(stateLock) {
          if (generation != currentGeneration) return
          currentGeneration++
          handleToStop = activeHandle
          activeHandle = null
          activeScanMode = null
          _state.value = BleScannerState.Failed(errorCode, scanErrorReason(errorCode))
        }
        safelyStopHandle(handleToStop)
      }
    }

  fun startScanning(scanMode: BleScanMode = BleScanMode.LOW_POWER): Boolean {
    val sys = systemStateProvider()
    synchronized(operationLock) {
      var previousHandleToStop: BleScannerHandle? = null
      val prep =
        synchronized(stateLock) {
          if (!sys.canScan) {
            currentGeneration++
            previousHandleToStop = activeHandle
            activeHandle = null
            activeScanMode = null
            _state.value = BleScannerState.Unavailable(unavailableReason(sys))
            null
          } else if (activeHandle != null && activeScanMode == scanMode && _state.value is BleScannerState.Scanning) {
            return true
          } else {
            val decision = rateLimiter.tryAcquireStartSlot()
            if (decision is ScanRateLimitDecision.Throttled) {
              currentGeneration++
              previousHandleToStop = activeHandle
              activeHandle = null
              activeScanMode = null
              _state.value = BleScannerState.Throttled(decision.retryAfterMs)
              null
            } else {
              val slotTimestampMs = (decision as ScanRateLimitDecision.Allowed).slotTimestampMs
              previousHandleToStop = activeHandle
              activeHandle = null
              val gen = ++currentGeneration
              activeScanMode = scanMode
              _state.value = BleScannerState.Scanning(gen, scanMode)
              ScanPrep(generation = gen, slotTimestampMs = slotTimestampMs)
            }
          }
        }

      safelyStopHandle(previousHandleToStop)
      if (prep == null) {
        return false
      }

      val abortedBeforeBackend =
        synchronized(stateLock) {
          prep.generation != currentGeneration || _state.value !is BleScannerState.Scanning
        }
      if (abortedBeforeBackend) {
        rateLimiter.releaseFailedStart(prep.slotTimestampMs)
        return false
      }

      val handle =
        try {
          backend.startScan(prep.generation, scanMode, backendCallbacks)
        } catch (_: Exception) {
          null
        }

      if (handle == null) {
        // Roll back only synchronous failures before reaching the Bluetooth stack.
        rateLimiter.releaseFailedStart(prep.slotTimestampMs)
        synchronized(stateLock) {
          if (prep.generation == currentGeneration && _state.value is BleScannerState.Scanning) {
            currentGeneration++
            activeScanMode = null
            _state.value = BleScannerState.Unavailable("BluetoothLeScanner unavailable or denied")
          }
        }
        return false
      }

      var orphanedHandle: BleScannerHandle? = null
      val startedSuccessfully =
        synchronized(stateLock) {
          if (prep.generation == currentGeneration && _state.value is BleScannerState.Scanning) {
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
      return startedSuccessfully
    }
  }

  fun onSystemStateChanged(systemState: BleSystemState) {
    synchronized(operationLock) {
      var handleToStop: BleScannerHandle? = null
      synchronized(stateLock) {
        if (!systemState.canScan) {
          val wasActiveOrBlocked =
            activeHandle != null ||
              _state.value is BleScannerState.Scanning ||
              _state.value is BleScannerState.Throttled ||
              _state.value is BleScannerState.Failed ||
              _state.value is BleScannerState.Unavailable
          currentGeneration++
          handleToStop = activeHandle
          activeHandle = null
          activeScanMode = null
          if (wasActiveOrBlocked) {
            _state.value = BleScannerState.Unavailable(unavailableReason(systemState))
          }
        }
      }
      safelyStopHandle(handleToStop)
    }
  }

  fun stopScanning() {
    synchronized(operationLock) {
      var handleToStop: BleScannerHandle?
      synchronized(stateLock) {
        currentGeneration++
        handleToStop = activeHandle
        activeHandle = null
        activeScanMode = null
        _state.value = BleScannerState.Stopped
      }
      safelyStopHandle(handleToStop)
    }
  }

  private fun unavailableReason(sys: BleSystemState): String =
    when {
      !sys.isBluetoothEnabled -> "Bluetooth adapter is not enabled"
      !sys.permissionStatus.missingScanPermissions.isEmpty() -> "Missing BLE scan runtime permission"
      sys.permissionStatus.requiresLocationModeForScan && !sys.permissionStatus.isLocationEnabled ->
        "System Location Mode required for BLE scan on API < 31"
      !sys.capabilityStatus.hasBleFeature -> "Device lacks BLE hardware feature"
      else -> "BLE scanner unavailable on this device"
    }

  private fun safelyStopHandle(handle: BleScannerHandle?) {
    if (handle == null) return
    try {
      handle.stop()
    } catch (_: Exception) {
      // Never propagate platform cleanup exceptions.
    }
  }

  private data class ScanPrep(
    val generation: Long,
    val slotTimestampMs: Long,
  )

  companion object {
    fun scanErrorReason(errorCode: Int): String =
      when (errorCode) {
        ScanCallback.SCAN_FAILED_ALREADY_STARTED -> "SCAN_FAILED_ALREADY_STARTED"
        ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "SCAN_FAILED_APPLICATION_REGISTRATION_FAILED"
        ScanCallback.SCAN_FAILED_INTERNAL_ERROR -> "SCAN_FAILED_INTERNAL_ERROR"
        ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED -> "SCAN_FAILED_FEATURE_UNSUPPORTED"
        else -> "SCAN_FAILED_$errorCode"
      }
  }
}
