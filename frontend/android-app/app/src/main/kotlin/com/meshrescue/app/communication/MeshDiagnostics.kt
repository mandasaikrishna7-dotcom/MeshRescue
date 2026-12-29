package com.meshrescue.app.communication

import com.meshrescue.app.communication.bluetooth.BleAdvertiserState
import com.meshrescue.app.communication.bluetooth.BleConnectionManager
import com.meshrescue.app.communication.bluetooth.BleConnectionManagerLifecycleState
import com.meshrescue.app.communication.bluetooth.BleConnectionManagerState
import com.meshrescue.app.communication.bluetooth.BleOperatingMode
import com.meshrescue.app.communication.bluetooth.BleRuntimeController
import com.meshrescue.app.communication.bluetooth.BleRuntimeState
import com.meshrescue.app.communication.bluetooth.BleScannerState
import com.meshrescue.app.communication.messaging.MeshOutboxRecord
import com.meshrescue.app.communication.messaging.OutboxState
import com.meshrescue.app.communication.wifi.WifiDirectLifecycleState
import com.meshrescue.app.communication.wifi.WifiDirectManager
import com.meshrescue.app.communication.wifi.WifiDirectManagerState
import com.meshrescue.app.domain.repository.MeshQueueRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

enum class ActiveMeshTransport {
  NONE,
  BLE_ONLY,
  WIFI_DIRECT_ONLY,
  BLE_AND_WIFI_DIRECT,
}

/**
 * Redacted, privacy-preserving snapshot of offline mesh transport health and queue counters.
 *
 * Security invariant: never exposes cryptographic keys, nonces, raw signatures, GPS/location
 * notes, emergency message text, or peer PII.
 */
data class MeshTransportDiagnosticSnapshot(
  val bluetoothAvailable: Boolean,
  val bluetoothEnabled: Boolean,
  val wifiDirectAvailable: Boolean,
  val wifiDirectReady: Boolean,
  val blePeerConnectionState: String,
  val wifiDirectConnectionState: String,
  val activeTransport: ActiveMeshTransport,
  val bleConnectedPeerCount: Int,
  val wifiDirectActiveSocketCount: Int,
  val pendingMessageCount: Int,
  val relayedMessageCount: Int,
  val failedTransferAttempts: Int,
  val lastFailureSummary: String?,
)

/**
 * Pure snapshot aggregator computing [MeshTransportDiagnosticSnapshot] without touching
 * cryptographic material or emergency payload contents.
 */
object MeshDiagnosticsSnapshotBuilder {
  fun build(
    bleRuntime: BleRuntimeState,
    bleConnections: BleConnectionManagerState,
    wifiDirect: WifiDirectManagerState,
    activeOutboxRecords: List<MeshOutboxRecord>,
  ): MeshTransportDiagnosticSnapshot {
    val bleSys = bleRuntime.systemState
    val wifiSys = wifiDirect.systemState

    val bluetoothAvailable =
      bleSys.capabilityStatus.hasBleFeature &&
        bleSys.capabilityStatus.hasBluetoothAdapter &&
        bleSys.capabilityStatus.operatingMode != BleOperatingMode.UNAVAILABLE
    val bluetoothEnabled = bleSys.isBluetoothEnabled

    val wifiDirectAvailable =
      wifiSys?.capabilityStatus?.hasWifiDirectFeature == true &&
        wifiSys.capabilityStatus.hasWifiP2pManager
    val wifiDirectReady = wifiSys?.isReadyForConnections == true

    val blePeerCount = bleConnections.activeConnections.size
    val blePeerState =
      when (bleConnections.lifecycleState) {
        BleConnectionManagerLifecycleState.ACTIVE ->
          "ACTIVE(out=${bleConnections.activeOutgoingCount},in=${bleConnections.activeIncomingCount},syncs=${bleConnections.totalCompletedSyncs})"
        BleConnectionManagerLifecycleState.PAUSED_BLUETOOTH_OFF -> "PAUSED_BLUETOOTH_OFF"
        BleConnectionManagerLifecycleState.STOPPED -> "STOPPED"
        BleConnectionManagerLifecycleState.SHUT_DOWN -> "SHUT_DOWN"
      }

    val wifiStateLabel =
      when (wifiDirect.lifecycleState) {
        WifiDirectLifecycleState.GROUP_FORMED,
        WifiDirectLifecycleState.TRANSFERRING,
        -> "${wifiDirect.lifecycleState.name}(role=${wifiDirect.groupRole.name},sockets=${wifiDirect.activeSocketCount})"
        else -> wifiDirect.lifecycleState.name
      }

    val bleTransportActive =
      bleRuntime.isRuntimeStarted &&
        !bleRuntime.isPausedBluetoothOff &&
        (
          bleConnections.isServerRunning ||
            blePeerCount > 0 ||
            bleRuntime.scannerState is BleScannerState.Scanning ||
            bleRuntime.advertiserState is BleAdvertiserState.Advertising
          )
    val wifiTransportActive =
      wifiDirect.lifecycleState == WifiDirectLifecycleState.GROUP_FORMED ||
        wifiDirect.lifecycleState == WifiDirectLifecycleState.TRANSFERRING ||
        wifiDirect.activeSocketCount > 0

    val activeTransport =
      when {
        bleTransportActive && wifiTransportActive -> ActiveMeshTransport.BLE_AND_WIFI_DIRECT
        bleTransportActive -> ActiveMeshTransport.BLE_ONLY
        wifiTransportActive -> ActiveMeshTransport.WIFI_DIRECT_ONLY
        else -> ActiveMeshTransport.NONE
      }

    val pendingCount = activeOutboxRecords.count { it.state == OutboxState.PENDING }
    val relayedCount = activeOutboxRecords.count { it.state == OutboxState.RELAYED }
    val totalFailures =
      bleConnections.totalConnectionFailures +
        bleConnections.totalAuthFailures +
        wifiDirect.totalFailedAttempts

    val failureParts = mutableListOf<String>()
    if (bleConnections.totalAuthFailures > 0) {
      failureParts.add("BLE_AUTH_FAILURES=${bleConnections.totalAuthFailures}")
    }
    if (bleConnections.totalConnectionFailures > 0 || bleConnections.lastStopReason != null) {
      val reasonTag = bleConnections.lastStopReason?.name ?: "CONNECTION_FAILURE"
      failureParts.add("BLE:$reasonTag")
    }
    if (wifiDirect.totalFailedAttempts > 0 || wifiDirect.lastStopReason != null) {
      val reasonTag = wifiDirect.lastStopReason?.name ?: "TRANSFER_FAILURE"
      failureParts.add("WIFI_DIRECT:$reasonTag")
    }

    return MeshTransportDiagnosticSnapshot(
      bluetoothAvailable = bluetoothAvailable,
      bluetoothEnabled = bluetoothEnabled,
      wifiDirectAvailable = wifiDirectAvailable,
      wifiDirectReady = wifiDirectReady,
      blePeerConnectionState = blePeerState,
      wifiDirectConnectionState = wifiStateLabel,
      activeTransport = activeTransport,
      bleConnectedPeerCount = blePeerCount,
      wifiDirectActiveSocketCount = wifiDirect.activeSocketCount,
      pendingMessageCount = pendingCount,
      relayedMessageCount = relayedCount,
      failedTransferAttempts = totalFailures,
      lastFailureSummary = if (failureParts.isEmpty()) null else failureParts.joinToString("; "),
    )
  }
}

/**
 * Lightweight reactive diagnostics monitor combining BLE runtime, BLE connections,
 * Wi-Fi Direct manager, and durable outbox state without exposing secrets or message payloads.
 */
class MeshDiagnosticsMonitor(
  private val bleRuntimeController: BleRuntimeController,
  private val bleConnectionManager: BleConnectionManager,
  private val wifiDirectManager: WifiDirectManager,
  private val meshQueueRepository: MeshQueueRepository,
) {
  fun observe(): Flow<MeshTransportDiagnosticSnapshot> =
    combine(
      bleRuntimeController.state,
      bleConnectionManager.state,
      wifiDirectManager.state,
      meshQueueRepository.observeActiveMessages(),
    ) { bleRuntime, bleConn, wifiState, activeOutbox ->
      MeshDiagnosticsSnapshotBuilder.build(
        bleRuntime = bleRuntime,
        bleConnections = bleConn,
        wifiDirect = wifiState,
        activeOutboxRecords = activeOutbox,
      )
    }

  suspend fun snapshot(): MeshTransportDiagnosticSnapshot =
    MeshDiagnosticsSnapshotBuilder.build(
      bleRuntime = bleRuntimeController.state.value,
      bleConnections = bleConnectionManager.state.value,
      wifiDirect = wifiDirectManager.state.value,
      activeOutboxRecords = meshQueueRepository.getAllActiveMessages(),
    )
}
