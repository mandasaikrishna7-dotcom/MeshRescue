package com.meshrescue.app.presentation.emergency

import com.meshrescue.app.communication.messaging.SosSubmissionCoordinator
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.MeshDeliveryState
import com.meshrescue.app.domain.repository.EmergencyRepository
import com.meshrescue.app.presentation.components.toMeshDeliveryDisplay
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EmergencyViewModelTest {
  private val testDispatcher = UnconfinedTestDispatcher()

  @Before
  fun setUp() {
    Dispatchers.setMain(testDispatcher)
  }

  @After
  fun tearDown() {
    Dispatchers.resetMain()
  }

  @Test
  fun sosPreset_defaultsToCriticalSeverity() {
    val repository = FakeEmergencyFormRepository()
    val viewModel = EmergencyViewModel(emergencyRepository = repository, initialSosPreset = true)

    assertEquals(EmergencySeverity.CRITICAL, viewModel.uiState.value.severity)
  }

  @Test
  fun submitEmergencyRequest_requiresLocationAndDetails() {
    val repository = FakeEmergencyFormRepository()
    val viewModel = EmergencyViewModel(emergencyRepository = repository, initialSosPreset = true)

    viewModel.submitEmergencyRequest()

    assertNotNull(viewModel.uiState.value.locationError)
    assertNotNull(viewModel.uiState.value.detailsError)
    assertEquals(0, repository.saved.size)
  }

  @Test
  fun submitEmergencyRequest_savesValidRequestThroughCoordinator() = runTest {
    val repository = FakeEmergencyFormRepository()
    val coordinatorCalls = AtomicInteger(0)
    val coordinator =
      SosSubmissionCoordinator(
        emergencyRepository = repository,
        requestWifiDirectSync = { coordinatorCalls.incrementAndGet() },
      )
    val viewModel =
      EmergencyViewModel(
        emergencyRepository = repository,
        sosSubmissionCoordinator = coordinator,
        initialSosPreset = true,
        timeProvider = { 123456L },
        idGenerator = { "fixed-id" },
      )

    viewModel.onCategorySelected(EmergencyCategory.MEDICAL)
    viewModel.onIncrementAffected()
    viewModel.onLocationChanged("Main Hall Gate B")
    viewModel.onDetailsChanged("Two injured civilians need first aid")
    viewModel.submitEmergencyRequest()

    assertNull(viewModel.uiState.value.locationError)
    assertNull(viewModel.uiState.value.detailsError)
    assertNull(viewModel.uiState.value.saveError)
    assertNotNull(viewModel.uiState.value.lastSavedRequest)
    assertEquals(1, repository.saved.size)
    assertEquals(1, coordinatorCalls.get())
    val saved = repository.saved.first()
    assertEquals("fixed-id", saved.id)
    assertEquals("Main Hall Gate B", saved.locationNote)
    assertEquals(2, saved.affectedPeople)
    assertEquals(EmergencyStatus.SAVED_LOCALLY, saved.status)
    assertEquals(123456L, saved.createdAtEpochMs)
  }

  @Test
  fun submitEmergencyRequest_surfacesErrorWhenRepositoryFails() = runTest {
    val repository = FakeEmergencyFormRepository(shouldFail = true)
    val viewModel = EmergencyViewModel(emergencyRepository = repository, initialSosPreset = true)

    viewModel.onLocationChanged("Bridge")
    viewModel.onDetailsChanged("Need rescue")
    viewModel.submitEmergencyRequest()

    assertEquals("Disk full", viewModel.uiState.value.saveError)
    assertNull(viewModel.uiState.value.lastSavedRequest)
  }

  @Test
  fun repeatedSubmitWhileSaving_preventsDuplicateSavesAndMeshNotifications() = runTest {
    val gate = CompletableDeferred<Unit>()
    val saveCalls = AtomicInteger(0)
    val queuedCalls = AtomicInteger(0)
    val seqId = AtomicInteger(0)
    val gatingRepo =
      object : EmergencyRepository {
        private val flow = MutableStateFlow<List<EmergencyRequest>>(emptyList())
        override fun observeAllRequests(): Flow<List<EmergencyRequest>> = flow
        override suspend fun getRequestById(id: String): EmergencyRequest? = flow.value.firstOrNull { it.id == id }
        override suspend fun saveRequest(request: EmergencyRequest): Result<Unit> {
          saveCalls.incrementAndGet()
          gate.await()
          flow.value = listOf(request) + flow.value
          return Result.success(Unit)
        }
        override suspend fun updateRequest(request: EmergencyRequest): Result<Unit> = Result.success(Unit)
        override suspend fun deleteRequest(id: String): Result<Unit> = Result.success(Unit)
      }
    val coordinator =
      SosSubmissionCoordinator(
        emergencyRepository = gatingRepo,
        requestWifiDirectSync = { queuedCalls.incrementAndGet() },
      )

    val viewModel =
      EmergencyViewModel(
        emergencyRepository = gatingRepo,
        sosSubmissionCoordinator = coordinator,
        initialSosPreset = true,
        timeProvider = { 10_000L },
        idGenerator = { "sos-${seqId.incrementAndGet()}" },
      )

    viewModel.onLocationChanged("West Pier")
    viewModel.onDetailsChanged("Flooding rising")
    viewModel.submitEmergencyRequest()
    // Second rapid tap while first save is suspended on gate MUST be ignored!
    viewModel.submitEmergencyRequest()
    viewModel.submitEmergencyRequest()

    assertTrue(viewModel.uiState.value.isSaving)
    gate.complete(Unit)
    advanceUntilIdle()

    assertFalse(viewModel.uiState.value.isSaving)
    assertEquals(1, saveCalls.get())
    assertEquals(1, queuedCalls.get())
    assertEquals("sos-1", viewModel.uiState.value.lastSavedRequest?.id)
  }

  @Test
  fun retryFailedSubmission_reusesSameRequestIdAndSucceeds() = runTest {
    val shouldFail = AtomicBoolean(true)
    val nextId = AtomicInteger(0)
    val repository = FakeEmergencyFormRepository(shouldFailFlag = shouldFail)
    val syncCalls = AtomicInteger(0)
    val coordinator =
      SosSubmissionCoordinator(
        emergencyRepository = repository,
        requestWifiDirectSync = { syncCalls.incrementAndGet() },
      )
    val viewModel =
      EmergencyViewModel(
        emergencyRepository = repository,
        sosSubmissionCoordinator = coordinator,
        initialSosPreset = true,
        timeProvider = { 50_000L },
        idGenerator = { "retry-id-${nextId.incrementAndGet()}" },
      )

    viewModel.onLocationChanged("Shelter B")
    viewModel.onDetailsChanged("Medical emergency")
    viewModel.submitEmergencyRequest()

    assertNotNull(viewModel.uiState.value.saveError)
    assertEquals(0, repository.saved.size)
    assertEquals(0, syncCalls.get())

    // Recover storage and tap Retry -> MUST reuse the exact same "retry-id-1" ID!
    shouldFail.set(false)
    viewModel.retryFailedSubmission()

    assertNull(viewModel.uiState.value.saveError)
    assertEquals(1, repository.saved.size)
    assertEquals("retry-id-1", repository.saved.single().id)
    assertEquals(1, syncCalls.get())
  }

  @Test
  fun lastSavedRequest_reflectsLiveDeliveryStateChangesAndHeadings() = runTest {
    val repository = FakeEmergencyFormRepository()
    val viewModel =
      EmergencyViewModel(
        emergencyRepository = repository,
        initialSosPreset = true,
        idGenerator = { "live-sos-1" },
      )

    viewModel.onLocationChanged("Clinic Gate")
    viewModel.onDetailsChanged("Urgent oxygen")
    viewModel.submitEmergencyRequest()

    // Simulate Room transitioning delivery state across mesh lifecycle without fake confirmations.
    val base = viewModel.uiState.value.lastSavedRequest!!
    assertEquals("Saved Locally", base.toMeshDeliveryDisplay().heading)
    assertEquals("Saved locally", base.toMeshDeliveryDisplay().label)

    repository.emitUpdatedState("live-sos-1", MeshDeliveryState.QUEUED_FOR_RELAY)
    assertEquals("SOS Queued Offline", viewModel.uiState.value.lastSavedRequest!!.toMeshDeliveryDisplay().heading)
    assertEquals("Waiting for nearby device", viewModel.uiState.value.lastSavedRequest!!.toMeshDeliveryDisplay().label)

    repository.emitUpdatedState("live-sos-1", MeshDeliveryState.RELAYED_TO_PEER)
    assertEquals("Relayed to Peer", viewModel.uiState.value.lastSavedRequest!!.toMeshDeliveryDisplay().heading)
    assertEquals("Relayed to peer", viewModel.uiState.value.lastSavedRequest!!.toMeshDeliveryDisplay().label)

    repository.emitUpdatedState("live-sos-1", MeshDeliveryState.CONFIRMED_BY_RESPONDER)
    assertEquals("Confirmed by Responder", viewModel.uiState.value.lastSavedRequest!!.toMeshDeliveryDisplay().heading)
    assertEquals("Received by responder", viewModel.uiState.value.lastSavedRequest!!.toMeshDeliveryDisplay().label)
  }

  @Test
  fun appScopedScheduling_completesWhenTransportFailureOccursOrAppScopeUsed() = runTest {
    val appScope = TestScope(StandardTestDispatcher(testScheduler))
    val repository = FakeEmergencyFormRepository()
    val wifiCalls = AtomicInteger(0)
    val coordinator =
      SosSubmissionCoordinator(
        emergencyRepository = repository,
        schedulingScope = appScope,
        tryStartUrgentBleService = { error("BLE disabled") },
        requestWifiDirectSync = { wifiCalls.incrementAndGet() },
      )
    val viewModel =
      EmergencyViewModel(
        emergencyRepository = repository,
        sosSubmissionCoordinator = coordinator,
        initialSosPreset = true,
        idGenerator = { "app-scoped-1" },
      )

    viewModel.onLocationChanged("Harbor")
    viewModel.onDetailsChanged("Power outage SOS")
    viewModel.submitEmergencyRequest()

    // Local persistence succeeded without surfacing BLE error; appScope runs transport wakeup.
    assertNull(viewModel.uiState.value.saveError)
    assertNotNull(viewModel.uiState.value.lastSavedRequest)
    appScope.advanceUntilIdle()
    assertEquals(1, wifiCalls.get())
  }
}

private class FakeEmergencyFormRepository(
  shouldFail: Boolean = false,
  private val shouldFailFlag: AtomicBoolean = AtomicBoolean(shouldFail),
) : EmergencyRepository {
  val saved = mutableListOf<EmergencyRequest>()
  private val flow = MutableStateFlow<List<EmergencyRequest>>(emptyList())

  override fun observeAllRequests(): Flow<List<EmergencyRequest>> = flow

  override suspend fun getRequestById(id: String): EmergencyRequest? =
    saved.firstOrNull { it.id == id }

  override suspend fun saveRequest(request: EmergencyRequest): Result<Unit> {
    if (shouldFailFlag.get()) return Result.failure(IllegalStateException("Disk full"))
    saved.add(0, request)
    flow.value = saved.toList()
    return Result.success(Unit)
  }

  fun emitUpdatedState(id: String, deliveryState: MeshDeliveryState) {
    val idx = saved.indexOfFirst { it.id == id }
    if (idx >= 0) {
      saved[idx] = saved[idx].copy(meshDeliveryState = deliveryState)
      flow.value = saved.toList()
    }
  }

  override suspend fun updateRequest(request: EmergencyRequest): Result<Unit> = Result.success(Unit)

  override suspend fun deleteRequest(id: String): Result<Unit> = Result.success(Unit)
}
