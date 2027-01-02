package com.meshrescue.app.presentation.map

import com.meshrescue.app.domain.model.BackendSyncRecord
import com.meshrescue.app.domain.model.BackendSyncState
import com.meshrescue.app.domain.model.CitizenEmergencyTracking
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.InboundTrustState
import com.meshrescue.app.domain.model.MeshDeliveryState
import com.meshrescue.app.domain.model.ResponderResponseStatus
import com.meshrescue.app.domain.repository.EmergencyRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
class CitizenTrackingViewModelTest {
  private val testDispatcher = UnconfinedTestDispatcher()

  @Before
  fun setUp() {
    Dispatchers.setMain(testDispatcher)
  }

  @After
  fun tearDown() {
    Dispatchers.resetMain()
  }

  private fun sampleSos(
    id: String = "req-1",
    deliveryState: MeshDeliveryState = MeshDeliveryState.QUEUED_FOR_RELAY,
    status: EmergencyStatus = EmergencyStatus.SAVED_LOCALLY,
    trustState: InboundTrustState = InboundTrustState.LOCAL_ORIGIN,
  ): EmergencyRequest =
    EmergencyRequest(
      id = id,
      category = EmergencyCategory.MEDICAL,
      severity = EmergencySeverity.CRITICAL,
      affectedPeople = 2,
      locationNote = "Harbor Pier 2",
      details = "Oxygen needed urgently",
      status = status,
      createdAtEpochMs = 1_735_700_000_000L,
      updatedAtEpochMs = 1_735_700_000_000L,
      originDeviceId = if (trustState == InboundTrustState.LOCAL_ORIGIN) "citizen-dev" else "peer-dev",
      originMessageId = "msg-$id",
      inboundTrustState = trustState,
      meshDeliveryState = deliveryState,
    )

  private fun verifiedTracking(
    requestId: String = "req-1",
    responseStatus: ResponderResponseStatus,
    trustState: InboundTrustState = InboundTrustState.MESH_RECEIVED_VERIFIED_RESPONDER,
  ): CitizenEmergencyTracking =
    CitizenEmergencyTracking(
      emergencyRequestId = requestId,
      responderDeviceId = "responder-dev-987654",
      verifiedAuthorityState = trustState,
      responseStatus = responseStatus,
      receivedAtEpochMs = 1_735_700_060_000L,
      statusUpdateMessageId = "upd-${responseStatus.name}",
      sequenceNumber = responseStatus.rank.toLong(),
      statusUpdatedAtEpochMs = 1_735_700_055_000L,
    )

  @Test
  fun queuedAndRelayedStates_neverReportVerifiedResponderReceiptOrProgress() = runTest {
    val repo = TrackingFakeEmergencyRepository()
    repo.setRequests(listOf(sampleSos("req-queued", MeshDeliveryState.QUEUED_FOR_RELAY)))

    val requestsVm = RequestsViewModel(repo)
    val detailVm = RequestDetailViewModel("req-queued", repo)
    val job1 = backgroundScope.launch(testDispatcher) { requestsVm.uiState.collect() }
    val job2 = backgroundScope.launch(testDispatcher) { detailVm.uiState.collect() }

    // 1. QUEUED_FOR_RELAY
    val queuedPres = detailVm.uiState.value.item!!.presentation
    assertFalse(queuedPres.hasVerifiedResponderReceipt)
    assertNull(queuedPres.verifiedTracking)
    assertNull(queuedPres.activeResponderStage)
    assertNotNull(queuedPres.noResponderUpdateNotice)
    assertEquals(
      TimelineStepState.COMPLETED,
      queuedPres.timelineSteps.first { it.id == DeliveryTimelineStepId.SAVED_LOCALLY }.state,
    )
    assertEquals(
      TimelineStepState.ACTIVE,
      queuedPres.timelineSteps.first { it.id == DeliveryTimelineStepId.WAITING_FOR_NEARBY_DEVICE }.state,
    )
    assertEquals(
      TimelineStepState.PENDING,
      queuedPres.timelineSteps.first { it.id == DeliveryTimelineStepId.RECEIVED_BY_RESPONDER }.state,
    )

    // 2. RELAYED_TO_PEER must still NOT claim responder receipt
    repo.setRequests(listOf(sampleSos("req-queued", MeshDeliveryState.RELAYED_TO_PEER)))
    val relayedPres = requestsVm.uiState.value.trackedItems.single().presentation
    assertFalse(relayedPres.hasVerifiedResponderReceipt)
    assertNull(relayedPres.verifiedTracking)
    assertNull(relayedPres.activeResponderStage)
    assertEquals(
      TimelineStepState.ACTIVE,
      relayedPres.timelineSteps.first { it.id == DeliveryTimelineStepId.RELAYED_THROUGH_MESH }.state,
    )
    assertEquals(
      TimelineStepState.PENDING,
      relayedPres.timelineSteps.first { it.id == DeliveryTimelineStepId.RECEIVED_BY_RESPONDER }.state,
    )
    assertEquals("Relayed through mesh", relayedPres.statusBadgeText)

    job1.cancel()
    job2.cancel()
  }

  @Test
  fun responderProgressStages_appearOnlyFromVerifiedPersistedTrackingAndSurviveRestart() = runTest {
    val repo = TrackingFakeEmergencyRepository()
    // Even if EmergencyRequest.status was mutated locally/unverified to IN_PROGRESS,
    // verified responder stage MUST remain null without verified persisted tracking.
    repo.setRequests(
      listOf(
        sampleSos(
          id = "req-1",
          deliveryState = MeshDeliveryState.RELAYED_TO_PEER,
          status = EmergencyStatus.IN_PROGRESS,
        ),
      ),
    )

    val detailVm = RequestDetailViewModel("req-1", repo)
    val job = backgroundScope.launch(testDispatcher) { detailVm.uiState.collect() }

    assertNull(detailVm.uiState.value.item!!.presentation.activeResponderStage)
    assertNull(detailVm.uiState.value.item!!.presentation.verifiedTracking)

    // Unverified tracking record must ALSO be ignored.
    repo.setTracking(
      verifiedTracking(
        requestId = "req-1",
        responseStatus = ResponderResponseStatus.ACKNOWLEDGED,
        trustState = InboundTrustState.MESH_RECEIVED_UNVERIFIED,
      ),
    )
    assertNull(detailVm.uiState.value.item!!.presentation.activeResponderStage)
    assertFalse(detailVm.uiState.value.item!!.presentation.hasVerifiedResponderReceipt)

    // Verified RECEIVED_BY_RESPONDER -> RECEIVED_BY_RESPONDER completed, no ACKNOWLEDGED yet
    repo.setRequests(listOf(sampleSos("req-1", MeshDeliveryState.CONFIRMED_BY_RESPONDER)))
    repo.setTracking(verifiedTracking("req-1", ResponderResponseStatus.RECEIVED_BY_RESPONDER))
    assertTrue(detailVm.uiState.value.item!!.presentation.hasVerifiedResponderReceipt)
    assertNull(detailVm.uiState.value.item!!.presentation.activeResponderStage)

    // Verified ACKNOWLEDGED -> IN_PROGRESS -> RESOLVED
    repo.setTracking(verifiedTracking("req-1", ResponderResponseStatus.ACKNOWLEDGED))
    assertEquals(
      ResponderProgressStage.ACKNOWLEDGED,
      detailVm.uiState.value.item!!.presentation.activeResponderStage,
    )

    repo.setTracking(verifiedTracking("req-1", ResponderResponseStatus.IN_PROGRESS))
    assertEquals(
      ResponderProgressStage.IN_PROGRESS,
      detailVm.uiState.value.item!!.presentation.activeResponderStage,
    )

    repo.setRequests(listOf(sampleSos("req-1", MeshDeliveryState.SYNCED_TO_GATEWAY)))
    repo.setTracking(verifiedTracking("req-1", ResponderResponseStatus.RESOLVED))
    val resolvedPres = detailVm.uiState.value.item!!.presentation
    assertEquals(ResponderProgressStage.RESOLVED, resolvedPres.activeResponderStage)
    assertEquals(
      TimelineStepState.COMPLETED,
      resolvedPres.timelineSteps.first { it.id == DeliveryTimelineStepId.SYNCED_TO_GATEWAY }.state,
    )

    job.cancel()

    // Recreate ViewModels from persisted repository (simulating app restart)
    val recreatedRequestsVm = RequestsViewModel(repo)
    val recreatedDetailVm = RequestDetailViewModel("req-1", repo)
    val j1 = backgroundScope.launch(testDispatcher) { recreatedRequestsVm.uiState.collect() }
    val j2 = backgroundScope.launch(testDispatcher) { recreatedDetailVm.uiState.collect() }

    assertEquals(
      ResponderProgressStage.RESOLVED,
      recreatedRequestsVm.uiState.value.trackedItems.single().presentation.activeResponderStage,
    )
    assertEquals(
      ResponderProgressStage.RESOLVED,
      recreatedDetailVm.uiState.value.item!!.presentation.activeResponderStage,
    )

    j1.cancel()
    j2.cancel()
  }

  @Test
  fun expiredDeliveryState_showsDistinctFailedExpiredNoticeAndPreservesFilters() = runTest {
    val repo = TrackingFakeEmergencyRepository()
    repo.setRequests(
      listOf(
        sampleSos("req-expired", MeshDeliveryState.EXPIRED_UNDELIVERED),
        sampleSos("req-ok", MeshDeliveryState.QUEUED_FOR_RELAY).copy(
          category = EmergencyCategory.SUPPLIES,
          severity = EmergencySeverity.MODERATE,
        ),
      ),
    )

    val requestsVm = RequestsViewModel(repo)
    val job = backgroundScope.launch(testDispatcher) { requestsVm.uiState.collect() }

    requestsVm.onFilterSelected(RequestsFilter.CRITICAL)
    val expiredItem = requestsVm.uiState.value.trackedItems.single()
    assertEquals("req-expired", expiredItem.request.id)
    assertFalse(expiredItem.presentation.hasVerifiedResponderReceipt)
    assertNotNull(expiredItem.presentation.failedOrExpiredNotice)
    assertEquals("Delivery Expired", expiredItem.presentation.statusBadgeText)
    assertEquals(
      TimelineStepState.EXPIRED,
      expiredItem.presentation.timelineSteps.first { it.id == DeliveryTimelineStepId.RECEIVED_BY_RESPONDER }.state,
    )

    job.cancel()
  }

  @Test
  fun backendGatewaySync_isDisplayedSeparatelyFromMeshDeliveryAndNeverGrantsResponderVerification() =
    runTest {
      val repo = TrackingFakeEmergencyRepository()
      val isOnline = MutableStateFlow(false)
      repo.setRequests(listOf(sampleSos("req-sync-1", MeshDeliveryState.QUEUED_FOR_RELAY)))
      repo.setBackendSync(
        BackendSyncRecord(
          emergencyRequestId = "req-sync-1",
          originMessageId = "msg-req-sync-1",
          originDeviceId = "citizen-dev",
          syncState = BackendSyncState.PENDING,
          updatedAtEpochMs = 1_735_700_000_000L,
        ),
      )

      val detailVm =
        RequestDetailViewModel(
          requestId = "req-sync-1",
          emergencyRepository = repo,
          internetConnectedFlow = isOnline,
        )
      val job = backgroundScope.launch(testDispatcher) { detailVm.uiState.collect() }

      assertEquals("Waiting for internet", detailVm.uiState.value.item!!.presentation.backendSync?.label)

      isOnline.value = true
      assertEquals("Upload queued", detailVm.uiState.value.item!!.presentation.backendSync?.label)

      repo.setBackendSync(
        BackendSyncRecord(
          emergencyRequestId = "req-sync-1",
          originMessageId = "msg-req-sync-1",
          originDeviceId = "citizen-dev",
          syncState = BackendSyncState.SYNCED_TO_GATEWAY,
          lastHttpStatus = 201,
          serverReceiptId = "srv-receipt-999",
          syncedAtEpochMs = 1_735_700_050_000L,
          updatedAtEpochMs = 1_735_700_050_000L,
        ),
      )
      val syncedPres = detailVm.uiState.value.item!!.presentation
      assertEquals("Synced to gateway", syncedPres.backendSync?.label)
      // Critical trust invariant: backend gateway sync never implies verified responder receipt or status.
      assertFalse(syncedPres.hasVerifiedResponderReceipt)
      assertNull(syncedPres.verifiedTracking)
      assertNull(syncedPres.activeResponderStage)
      assertEquals(
        TimelineStepState.PENDING,
        syncedPres.timelineSteps.first { it.id == DeliveryTimelineStepId.RECEIVED_BY_RESPONDER }.state,
      )

      job.cancel()
    }

  @Test
  fun cachedAssignmentAndVolunteerLabel_remainVisibleOffline() = runTest {
    val repo = TrackingFakeEmergencyRepository()
    repo.setRequests(listOf(sampleSos("req-asgn-1", MeshDeliveryState.SYNCED_TO_GATEWAY)))
    repo.setBackendSync(
      BackendSyncRecord(
        emergencyRequestId = "req-asgn-1",
        originMessageId = "msg-req-asgn-1",
        originDeviceId = "citizen-dev",
        syncState = BackendSyncState.SYNCED_TO_GATEWAY,
        lastHttpStatus = 201,
        serverReceiptId = "srv-receipt-asgn",
        syncedAtEpochMs = 1_735_700_050_000L,
        updatedAtEpochMs = 1_735_700_060_000L,
        assignmentStatus = "EN_ROUTE",
        assignedVolunteerLabel = "volunteer1@meshrescue.org",
        assignmentUpdatedAtEpochMs = 1_735_700_060_000L,
      ),
    )

    val isOnline = MutableStateFlow(false)
    val detailVm =
      RequestDetailViewModel(
        requestId = "req-asgn-1",
        emergencyRepository = repo,
        internetConnectedFlow = isOnline,
      )
    val job = backgroundScope.launch(testDispatcher) { detailVm.uiState.collect() }

    val pres = detailVm.uiState.value.item!!.presentation
    assertNotNull(pres.backendSync)
    assertEquals("En Route", pres.backendSync!!.assignmentStatusLabel)
    assertEquals("volunteer1@meshrescue.org", pres.backendSync!!.assignedVolunteerLabel)

    job.cancel()
  }
}

private class TrackingFakeEmergencyRepository : EmergencyRepository {
  private val requestsFlow = MutableStateFlow<List<EmergencyRequest>>(emptyList())
  private val trackingFlow = MutableStateFlow<Map<String, CitizenEmergencyTracking>>(emptyMap())
  private val backendSyncFlow = MutableStateFlow<Map<String, BackendSyncRecord>>(emptyMap())

  fun setRequests(requests: List<EmergencyRequest>) {
    requestsFlow.value = requests
  }

  fun setTracking(tracking: CitizenEmergencyTracking) {
    trackingFlow.value = trackingFlow.value + (tracking.emergencyRequestId to tracking)
  }

  fun setBackendSync(record: BackendSyncRecord) {
    backendSyncFlow.value = backendSyncFlow.value + (record.emergencyRequestId to record)
  }

  override fun observeAllRequests(): Flow<List<EmergencyRequest>> = requestsFlow

  override fun observeResponseTracking(): Flow<Map<String, CitizenEmergencyTracking>> = trackingFlow

  override fun observeResponseTrackingForRequest(
    emergencyRequestId: String,
  ): Flow<CitizenEmergencyTracking?> = trackingFlow.map { it[emergencyRequestId] }

  override suspend fun getResponseTrackingForRequest(
    emergencyRequestId: String,
  ): CitizenEmergencyTracking? = trackingFlow.value[emergencyRequestId]

  override fun observeBackendSync(): Flow<Map<String, BackendSyncRecord>> = backendSyncFlow

  override fun observeBackendSyncForRequest(
    emergencyRequestId: String,
  ): Flow<BackendSyncRecord?> = backendSyncFlow.map { it[emergencyRequestId] }

  override suspend fun getBackendSyncForRequest(
    emergencyRequestId: String,
  ): BackendSyncRecord? = backendSyncFlow.value[emergencyRequestId]

  override suspend fun getRequestById(id: String): EmergencyRequest? =
    requestsFlow.value.firstOrNull { it.id == id }

  override suspend fun saveRequest(request: EmergencyRequest): Result<Unit> {
    requestsFlow.value = listOf(request) + requestsFlow.value
    return Result.success(Unit)
  }

  override suspend fun updateRequest(request: EmergencyRequest): Result<Unit> {
    requestsFlow.value = requestsFlow.value.map { if (it.id == request.id) request else it }
    return Result.success(Unit)
  }

  override suspend fun deleteRequest(id: String): Result<Unit> {
    requestsFlow.value = requestsFlow.value.filterNot { it.id == id }
    return Result.success(Unit)
  }
}
