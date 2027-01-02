package com.meshrescue.app.data.repository

import android.content.Context
import com.meshrescue.app.communication.MeshDiagnosticsMonitor
import com.meshrescue.app.communication.bluetooth.AndroidBleAdvertiserBackend
import com.meshrescue.app.communication.bluetooth.AndroidBleBatteryStateProvider
import com.meshrescue.app.communication.bluetooth.AndroidBleGattClientBackend
import com.meshrescue.app.communication.bluetooth.AndroidBleGattServerBackend
import com.meshrescue.app.communication.bluetooth.AndroidBleScannerBackend
import com.meshrescue.app.communication.bluetooth.AndroidBleSystemStateObserver
import com.meshrescue.app.communication.bluetooth.BleAdvertiseRequest
import com.meshrescue.app.communication.bluetooth.BleAdvertiserManager
import com.meshrescue.app.communication.bluetooth.BleAdvertiserState
import com.meshrescue.app.communication.bluetooth.BleCapabilityChecker
import com.meshrescue.app.communication.bluetooth.BleConnectionManager
import com.meshrescue.app.communication.bluetooth.BleGattClient
import com.meshrescue.app.communication.bluetooth.BleGattServer
import com.meshrescue.app.communication.bluetooth.BleInventorySyncAdapter
import com.meshrescue.app.communication.bluetooth.BlePermissionChecker
import com.meshrescue.app.communication.bluetooth.BlePowerPolicy
import com.meshrescue.app.communication.bluetooth.BleProtocolConstants
import com.meshrescue.app.communication.bluetooth.BleRuntimeController
import com.meshrescue.app.communication.bluetooth.BleScanRateLimiter
import com.meshrescue.app.communication.bluetooth.BleScannerManager
import com.meshrescue.app.communication.bluetooth.BleServiceController
import com.meshrescue.app.communication.bluetooth.MutableBleGattServerListener
import com.meshrescue.app.communication.discovery.PeerDiscoveryManager
import com.meshrescue.app.communication.messaging.AndroidKeystoreDeviceIdentity
import com.meshrescue.app.communication.messaging.AuthorityTrustVerifier
import com.meshrescue.app.communication.messaging.BleOutboxSummaryBuilder
import com.meshrescue.app.communication.messaging.BundledAgencyTrustVerifier
import com.meshrescue.app.communication.messaging.EnvelopeSecurityProcessor
import com.meshrescue.app.communication.messaging.MeshRouter
import com.meshrescue.app.communication.messaging.MessageSigner
import com.meshrescue.app.communication.messaging.ResponderCredentialProvider
import com.meshrescue.app.communication.messaging.SosSubmissionCoordinator
import com.meshrescue.app.communication.messaging.UnprovisionedResponderCredentialProvider
import com.meshrescue.app.communication.messaging.VolunteerMissionCoordinator
import com.meshrescue.app.communication.sync.AndroidInternetConnectivityObserver
import com.meshrescue.app.communication.sync.AndroidKeystoreAuthTokenStore
import com.meshrescue.app.communication.sync.BackendAssignmentApiClient
import com.meshrescue.app.communication.sync.BackendAssignmentSyncCoordinator
import com.meshrescue.app.communication.sync.BackendAuthApiClient
import com.meshrescue.app.communication.sync.BackendGatewayAuthManager
import com.meshrescue.app.communication.sync.BackendSyncApiClient
import com.meshrescue.app.communication.sync.BackendSyncCoordinator
import com.meshrescue.app.communication.sync.BackendSyncScheduler
import com.meshrescue.app.communication.sync.HttpBackendAssignmentApiClient
import com.meshrescue.app.communication.sync.HttpBackendAuthApiClient
import com.meshrescue.app.communication.sync.HttpBackendSyncApiClient
import com.meshrescue.app.communication.sync.SharedPrefsBackendBaseUrlStore
import com.meshrescue.app.communication.wifi.AndroidWifiDirectBackend
import com.meshrescue.app.communication.wifi.AndroidWifiDirectSystemStateObserver
import com.meshrescue.app.communication.wifi.WifiDirectCapabilityChecker
import com.meshrescue.app.communication.wifi.WifiDirectManager
import com.meshrescue.app.communication.wifi.WifiDirectPermissionChecker
import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.data.local.database.DatabaseTransactionRunner
import com.meshrescue.app.data.local.database.MeshRescueDatabase
import com.meshrescue.app.data.local.database.RoomTransactionRunner
import com.meshrescue.app.domain.repository.EmergencyRepository
import com.meshrescue.app.domain.repository.MeshQueueRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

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

  private val wifiRuntimeScope: CoroutineScope by lazy {
    CoroutineScope(SupervisorJob() + Dispatchers.Default)
  }

  val messageSigner: MessageSigner by lazy {
    AndroidKeystoreDeviceIdentity()
  }

  val sessionStateRepository: SessionStateRepository by lazy {
    PersistentSessionStateRepository(
      volunteerProfileDao = database.volunteerProfileDao(),
    )
  }

  val envelopeSecurityProcessor: EnvelopeSecurityProcessor by lazy {
    EnvelopeSecurityProcessor()
  }

  val authorityTrustVerifier: AuthorityTrustVerifier by lazy {
    // No agency root keys are bundled in the default build; keeps responder verification strict.
    BundledAgencyTrustVerifier()
  }

  val responderCredentialProvider: ResponderCredentialProvider by lazy {
    UnprovisionedResponderCredentialProvider
  }

  val emergencyRepository: EmergencyRepository by lazy {
    RoomEmergencyRepository(
      emergencyDao = database.emergencyDao(),
      meshOutboxDao = database.meshOutboxDao(),
      seenMessageDao = database.seenMessageDao(),
      transactionRunner = transactionRunner,
      messageSigner = messageSigner,
      securityProcessor = envelopeSecurityProcessor,
      roleProvider = { sessionStateRepository.selectedRole.value },
      responderTrackingDao = database.responderTrackingDao(),
      backendSyncDao = database.backendSyncDao(),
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
      responderTrackingDao = database.responderTrackingDao(),
    )
  }

  val meshRouter: MeshRouter by lazy {
    MeshRouter(
      queueRepository = meshQueueRepository,
      signer = messageSigner,
      securityProcessor = envelopeSecurityProcessor,
      authorityVerifier = authorityTrustVerifier,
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

  private val gattServerListenerBridge = MutableBleGattServerListener()

  val bleInventorySyncAdapter: BleInventorySyncAdapter by lazy {
    BleInventorySyncAdapter(
      meshRouter = meshRouter,
      localDeviceId = messageSigner.deviceId,
      isMessageAlreadyKnown = { messageId -> meshQueueRepository.isDuplicateMessage(messageId) },
    )
  }

  val bleGattClients: List<BleGattClient> by lazy {
    List(BleProtocolConstants.MAX_CONCURRENT_OUTGOING_GATT_CRITICAL) {
      BleGattClient(
        systemStateProvider = { bleSystemStateObserver.state.value },
        peerDiscoveryManager = peerDiscoveryManager,
        backend = AndroidBleGattClientBackend(appContext),
      )
    }
  }

  val bleGattClient: BleGattClient
    get() = bleGattClients.first()

  val bleGattServer: BleGattServer by lazy {
    BleGattServer(
      systemStateProvider = { bleSystemStateObserver.state.value },
      backend = AndroidBleGattServerBackend(appContext),
      listener = gattServerListenerBridge,
    )
  }

  val bleConnectionManager: BleConnectionManager by lazy {
    BleConnectionManager(
      identitySigner = messageSigner,
      syncAdapter = bleInventorySyncAdapter,
      systemStateProvider = { bleSystemStateObserver.state.value },
      peerDiscoveryManager = peerDiscoveryManager,
      gattClients = bleGattClients,
      gattServer = bleGattServer,
      coroutineScope = bleRuntimeScope,
      localEphemeralTagProvider = {
        when (val advState = bleAdvertiserManager.state.value) {
          is BleAdvertiserState.Advertising -> advState.ephemeralNodeTag
          is BleAdvertiserState.Starting -> advState.ephemeralNodeTag
          else -> null
        }
      },
      onLocalEqualTagCollision = { bleAdvertiserManager.rotateTagAndRestart() },
    ).also { manager ->
      gattServerListenerBridge.setDelegate(manager.serverListener)
    }
  }

  @Volatile
  private var cachedAdvertiseSummary: BleAdvertiseRequest = BleAdvertiseRequest()

  val bleRuntimeController: BleRuntimeController by lazy {
    BleRuntimeController(
      systemStateObserver = bleSystemStateObserver,
      advertiserManager = bleAdvertiserManager,
      scannerManager = bleScannerManager,
      peerDiscoveryManager = peerDiscoveryManager,
      powerPolicy = blePowerPolicy,
      batteryStateProvider = bleBatteryStateProvider,
      coroutineScope = bleRuntimeScope,
      advertiseRequestProvider = {
        cachedAdvertiseSummary.copy(
          wifiDirectReady = wifiDirectSystemStateObserver.state.value.isReadyForConnections,
        )
      },
      connectionManager = bleConnectionManager,
      advertiseSummaryFlow =
        meshQueueRepository
          .observeActiveMessages()
          .map { active -> BleOutboxSummaryBuilder.fromActiveMessages(active) }
          .catch { emit(BleAdvertiseRequest()) },
      onAdvertiseSummaryUpdated = { summary -> cachedAdvertiseSummary = summary },
    )
  }

  val bleServiceController: BleServiceController by lazy {
    BleServiceController(
      context = appContext,
      runtimeController = bleRuntimeController,
      systemStateObserver = bleSystemStateObserver,
    )
  }

  val wifiDirectPermissionChecker: WifiDirectPermissionChecker by lazy {
    WifiDirectPermissionChecker(appContext)
  }

  val wifiDirectCapabilityChecker: WifiDirectCapabilityChecker by lazy {
    WifiDirectCapabilityChecker(appContext, wifiDirectPermissionChecker)
  }

  val wifiDirectSystemStateObserver: AndroidWifiDirectSystemStateObserver by lazy {
    AndroidWifiDirectSystemStateObserver(
      context = appContext,
      permissionChecker = wifiDirectPermissionChecker,
      capabilityChecker = wifiDirectCapabilityChecker,
    )
  }

  val wifiDirectManager: WifiDirectManager by lazy {
    WifiDirectManager(
      identitySigner = messageSigner,
      meshRouter = meshRouter,
      isMessageAlreadyKnown = { messageId -> meshQueueRepository.isDuplicateMessage(messageId) },
      systemStateObserver = wifiDirectSystemStateObserver,
      backend = AndroidWifiDirectBackend(appContext, wifiDirectPermissionChecker),
      coroutineScope = wifiRuntimeScope,
      autoConnectDiscoveredPeers = true,
      retryCountsProvider = {
        meshQueueRepository.getAllActiveMessages().associate { it.messageId to it.retryCount }
      },
    )
  }

  val meshDiagnosticsMonitor: MeshDiagnosticsMonitor by lazy {
    MeshDiagnosticsMonitor(
      bleRuntimeController = bleRuntimeController,
      bleConnectionManager = bleConnectionManager,
      wifiDirectManager = wifiDirectManager,
      meshQueueRepository = meshQueueRepository,
    )
  }

  val internetConnectivityObserver: AndroidInternetConnectivityObserver by lazy {
    AndroidInternetConnectivityObserver(appContext)
  }

  val backendBaseUrlStore: SharedPrefsBackendBaseUrlStore by lazy {
    SharedPrefsBackendBaseUrlStore(appContext)
  }

  val backendAuthTokenStore: AndroidKeystoreAuthTokenStore by lazy {
    AndroidKeystoreAuthTokenStore(appContext)
  }

  val backendSyncApiClient: BackendSyncApiClient by lazy {
    HttpBackendSyncApiClient(
      baseUrlProvider = { backendBaseUrlStore.getBaseUrl() },
    )
  }

  val backendSyncCoordinator: BackendSyncCoordinator by lazy {
    BackendSyncCoordinator(
      emergencyDao = database.emergencyDao(),
      backendSyncDao = database.backendSyncDao(),
      transactionRunner = transactionRunner,
      apiClient = backendSyncApiClient,
      authProvider = backendAuthTokenStore,
      connectivityObserver = internetConnectivityObserver,
      baseUrlProvider = { backendBaseUrlStore.getBaseUrl() },
    )
  }

  val backendSyncScheduler: BackendSyncScheduler by lazy {
    BackendSyncScheduler(appContext)
  }

  val backendAuthApiClient: BackendAuthApiClient by lazy {
    HttpBackendAuthApiClient(
      baseUrlProvider = { backendBaseUrlStore.getBaseUrl() },
    )
  }

  val backendAssignmentApiClient: BackendAssignmentApiClient by lazy {
    HttpBackendAssignmentApiClient(
      baseUrlProvider = { backendBaseUrlStore.getBaseUrl() },
    )
  }

  val backendAssignmentSyncCoordinator: BackendAssignmentSyncCoordinator by lazy {
    BackendAssignmentSyncCoordinator(
      assignmentDao = database.backendAssignmentDao(),
      transactionRunner = transactionRunner,
      apiClient = backendAssignmentApiClient,
      authProvider = backendAuthTokenStore,
      connectivityObserver = internetConnectivityObserver,
      baseUrlProvider = { backendBaseUrlStore.getBaseUrl() },
      scheduleBackgroundSync = { backendSyncScheduler.scheduleSync() },
    )
  }

  val backendGatewayAuthManager: BackendGatewayAuthManager by lazy {
    BackendGatewayAuthManager(
      baseUrlStore = backendBaseUrlStore,
      tokenStore = backendAuthTokenStore,
      authApiClient = backendAuthApiClient,
      onAuthenticationReady = {
        backendSyncCoordinator.onAuthenticationRestored()
        backendAssignmentSyncCoordinator.syncPendingResponses()
        backendAssignmentSyncCoordinator.refreshAssignedMissions()
      },
      scheduleBackgroundSync = { backendSyncScheduler.scheduleSync() },
      synchronizePendingNow = {
        val batch = backendSyncCoordinator.synchronizePending()
        backendSyncCoordinator.refreshCitizenSyncedStatuses()
        backendAssignmentSyncCoordinator.syncPendingResponses()
        backendAssignmentSyncCoordinator.refreshAssignedMissions()
        batch
      },
    )
  }

  val sosSubmissionCoordinator: SosSubmissionCoordinator by lazy {
    SosSubmissionCoordinator.createAndroid(
      emergencyRepository = emergencyRepository,
      meshQueueRepository = meshQueueRepository,
      schedulingScope = bleRuntimeScope,
      bleSystemStateObserver = bleSystemStateObserver,
      bleServiceController = bleServiceController,
      bleRuntimeController = bleRuntimeController,
      bleConnectionManager = bleConnectionManager,
      wifiDirectManager = wifiDirectManager,
      updateCachedAdvertiseSummary = { summary -> cachedAdvertiseSummary = summary },
      wifiDirectReadyProvider = { wifiDirectSystemStateObserver.state.value.isReadyForConnections },
      requestBackendSync = { backendSyncScheduler.scheduleSync() },
    )
  }

  val volunteerMissionCoordinator: VolunteerMissionCoordinator by lazy {
    VolunteerMissionCoordinator.createAndroid(
      emergencyDao = database.emergencyDao(),
      volunteerMissionDao = database.volunteerMissionDao(),
      meshOutboxDao = database.meshOutboxDao(),
      seenMessageDao = database.seenMessageDao(),
      transactionRunner = transactionRunner,
      messageSigner = messageSigner,
      authorityVerifier = authorityTrustVerifier,
      credentialProvider = responderCredentialProvider,
      securityProcessor = envelopeSecurityProcessor,
      meshQueueRepository = meshQueueRepository,
      schedulingScope = bleRuntimeScope,
      bleSystemStateObserver = bleSystemStateObserver,
      bleServiceController = bleServiceController,
      bleRuntimeController = bleRuntimeController,
      bleConnectionManager = bleConnectionManager,
      wifiDirectManager = wifiDirectManager,
      updateCachedAdvertiseSummary = { summary -> cachedAdvertiseSummary = summary },
      wifiDirectReadyProvider = { wifiDirectSystemStateObserver.state.value.isReadyForConnections },
    )
  }
}
