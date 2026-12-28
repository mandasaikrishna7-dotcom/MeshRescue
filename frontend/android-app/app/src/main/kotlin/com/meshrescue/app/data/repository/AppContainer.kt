package com.meshrescue.app.data.repository

import android.content.Context
import com.meshrescue.app.communication.bluetooth.AndroidBleAdvertiserBackend
import com.meshrescue.app.communication.bluetooth.AndroidBleBatteryStateProvider
import com.meshrescue.app.communication.bluetooth.AndroidBleScannerBackend
import com.meshrescue.app.communication.bluetooth.AndroidBleSystemStateObserver
import com.meshrescue.app.communication.bluetooth.BleAdvertiserManager
import com.meshrescue.app.communication.bluetooth.BleCapabilityChecker
import com.meshrescue.app.communication.bluetooth.BlePermissionChecker
import com.meshrescue.app.communication.bluetooth.BlePowerPolicy
import com.meshrescue.app.communication.bluetooth.BleRuntimeController
import com.meshrescue.app.communication.bluetooth.BleScanRateLimiter
import com.meshrescue.app.communication.bluetooth.BleScannerManager
import com.meshrescue.app.communication.bluetooth.BleServiceController
import com.meshrescue.app.communication.discovery.PeerDiscoveryManager
import com.meshrescue.app.communication.messaging.AndroidKeystoreDeviceIdentity
import com.meshrescue.app.communication.messaging.BundledAgencyTrustVerifier
import com.meshrescue.app.communication.messaging.EnvelopeSecurityProcessor
import com.meshrescue.app.communication.messaging.MeshRouter
import com.meshrescue.app.communication.messaging.MessageSigner
import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.data.local.database.DatabaseTransactionRunner
import com.meshrescue.app.data.local.database.MeshRescueDatabase
import com.meshrescue.app.data.local.database.RoomTransactionRunner
import com.meshrescue.app.domain.repository.EmergencyRepository
import com.meshrescue.app.domain.repository.MeshQueueRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class AppContainer(context: Context) {
  private val appContext = context.applicationContext

  private val database: MeshRescueDatabase by lazy {
    MeshRescueDatabase.getInstance(appContext)
  }

  private val transactionRunner: DatabaseTransactionRunner by lazy {
    RoomTransactionRunner(database)
  }

  private val bleRuntimeScope: CoroutineScope by lazy {
    CoroutineScope(SupervisorJob() + Dispatchers.Default)
  }

  val messageSigner: MessageSigner by lazy {
    AndroidKeystoreDeviceIdentity()
  }

  val sessionStateRepository: SessionStateRepository by lazy {
    InMemorySessionStateRepository()
  }

  val emergencyRepository: EmergencyRepository by lazy {
    RoomEmergencyRepository(
      emergencyDao = database.emergencyDao(),
      meshOutboxDao = database.meshOutboxDao(),
      seenMessageDao = database.seenMessageDao(),
      transactionRunner = transactionRunner,
      messageSigner = messageSigner,
      roleProvider = { sessionStateRepository.selectedRole.value },
    )
  }

  val meshQueueRepository: MeshQueueRepository by lazy {
    RoomMeshQueueRepository(
      emergencyDao = database.emergencyDao(),
      meshOutboxDao = database.meshOutboxDao(),
      seenMessageDao = database.seenMessageDao(),
      deliveryAckDao = database.deliveryAckDao(),
      peerRelayDao = database.peerRelayDao(),
      transactionRunner = transactionRunner,
    )
  }

  val meshRouter: MeshRouter by lazy {
    MeshRouter(
      queueRepository = meshQueueRepository,
      signer = messageSigner,
      securityProcessor = EnvelopeSecurityProcessor(),
      authorityVerifier = BundledAgencyTrustVerifier(),
      uuidGenerator = UuidV7Generator(),
    )
  }

  val peerDiscoveryManager: PeerDiscoveryManager by lazy {
    PeerDiscoveryManager()
  }

  val blePermissionChecker: BlePermissionChecker by lazy {
    BlePermissionChecker(appContext)
  }

  val bleCapabilityChecker: BleCapabilityChecker by lazy {
    BleCapabilityChecker(appContext, blePermissionChecker)
  }

  val bleSystemStateObserver: AndroidBleSystemStateObserver by lazy {
    AndroidBleSystemStateObserver(appContext, blePermissionChecker, bleCapabilityChecker)
  }

  val bleScanRateLimiter: BleScanRateLimiter by lazy {
    BleScanRateLimiter()
  }

  val bleBatteryStateProvider: AndroidBleBatteryStateProvider by lazy {
    AndroidBleBatteryStateProvider(appContext)
  }

  val blePowerPolicy: BlePowerPolicy by lazy {
    BlePowerPolicy()
  }

  val bleAdvertiserManager: BleAdvertiserManager by lazy {
    BleAdvertiserManager(
      systemStateProvider = { bleSystemStateObserver.state.value },
      backend = AndroidBleAdvertiserBackend(appContext),
      onAdvertiseStartFailureChanged = { bleSystemStateObserver.reportAdvertiseStartFailure(it) },
    )
  }

  val bleScannerManager: BleScannerManager by lazy {
    BleScannerManager(
      systemStateProvider = { bleSystemStateObserver.state.value },
      backend = AndroidBleScannerBackend(appContext),
      rateLimiter = bleScanRateLimiter,
      peerDiscoveryManager = peerDiscoveryManager,
    )
  }

  val bleRuntimeController: BleRuntimeController by lazy {
    BleRuntimeController(
      systemStateObserver = bleSystemStateObserver,
      advertiserManager = bleAdvertiserManager,
      scannerManager = bleScannerManager,
      peerDiscoveryManager = peerDiscoveryManager,
      powerPolicy = blePowerPolicy,
      batteryStateProvider = bleBatteryStateProvider,
      coroutineScope = bleRuntimeScope,
    )
  }

  val bleServiceController: BleServiceController by lazy {
    BleServiceController(
      context = appContext,
      runtimeController = bleRuntimeController,
      systemStateObserver = bleSystemStateObserver,
    )
  }
}
