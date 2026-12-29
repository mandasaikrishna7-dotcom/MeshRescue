package com.meshrescue.app.data.repository

import com.meshrescue.app.data.local.dao.VolunteerProfileDao
import com.meshrescue.app.data.local.entity.VolunteerCapabilityCodec
import com.meshrescue.app.data.local.entity.VolunteerProfileEntity
import com.meshrescue.app.domain.model.UserRole
import com.meshrescue.app.domain.model.VolunteerProfile
import com.meshrescue.app.presentation.volunteer.VolunteerViewModel
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PersistentSessionStateRepositoryTest {
  private val mainDispatcher = UnconfinedTestDispatcher()

  @Before
  fun setUp() {
    Dispatchers.setMain(mainDispatcher)
  }

  @After
  fun tearDown() {
    Dispatchers.resetMain()
  }

  private class FakeVolunteerProfileDao : VolunteerProfileDao {
    private val stored = MutableStateFlow<VolunteerProfileEntity?>(null)

    override fun observeProfile(profileId: String): Flow<VolunteerProfileEntity?> = stored

    override suspend fun getProfile(profileId: String): VolunteerProfileEntity? =
      stored.value?.takeIf { it.profileId == profileId }

    override suspend fun upsert(entity: VolunteerProfileEntity) {
      stored.value = entity
    }
  }

  @Test
  fun volunteerProfile_persistsAvailabilityCapabilitiesAndTimestampAcrossRecreationAndNeverPersistsRole() =
    runTest(StandardTestDispatcher()) {
      val clock = AtomicLong(1_735_600_000_000L)
      val dao = FakeVolunteerProfileDao()
      val repo1 =
        PersistentSessionStateRepository(
          volunteerProfileDao = dao,
          timeProvider = { clock.get() },
          ioDispatcher = StandardTestDispatcher(testScheduler),
          coroutineScope = backgroundScope,
        )
      runCurrent()

      // Settings role preview is session-only and must NOT be persisted across repository recreation.
      repo1.selectRole(UserRole.ADMIN)
      assertEquals(UserRole.ADMIN, repo1.selectedRole.value)

      repo1.setVolunteerAvailable(true)
      clock.set(1_735_600_005_000L)
      repo1.toggleVolunteerCapability("Search & Rescue")
      clock.set(1_735_600_010_000L)
      repo1.toggleVolunteerCapability("First Aid & Triage")
      repo1.awaitPendingWrites()

      assertTrue(repo1.volunteerAvailable.value)
      assertEquals(setOf("Search & Rescue"), repo1.volunteerCapabilities.value)
      assertEquals(1_735_600_010_000L, repo1.volunteerProfileUpdatedAtEpochMs.value)

      // Recreate repository backed by the same DAO (simulating process restart).
      val repo2 =
        PersistentSessionStateRepository(
          volunteerProfileDao = dao,
          timeProvider = { clock.get() },
          ioDispatcher = StandardTestDispatcher(testScheduler),
          coroutineScope = backgroundScope,
        )
      val restored = repo2.reloadFromStore()
      runCurrent()

      assertTrue(restored.isAvailable)
      assertTrue(repo2.volunteerAvailable.value)
      assertEquals(setOf("Search & Rescue"), restored.capabilities)
      assertEquals(setOf("Search & Rescue"), repo2.volunteerCapabilities.value)
      assertEquals(1_735_600_010_000L, restored.updatedAtEpochMs)
      assertEquals(1_735_600_010_000L, repo2.volunteerProfileUpdatedAtEpochMs.value)
      // Role preview MUST reset to CITIZEN after recreation!
      assertEquals(UserRole.CITIZEN, repo2.selectedRole.value)
    }

  @Test
  fun emptyCapabilitySelection_persistsAcrossRecreationWithoutRevertingToDefault() =
    runTest(StandardTestDispatcher()) {
      val clock = AtomicLong(2_000L)
      val dao = FakeVolunteerProfileDao()
      val repo1 =
        PersistentSessionStateRepository(
          volunteerProfileDao = dao,
          timeProvider = { clock.get() },
          ioDispatcher = StandardTestDispatcher(testScheduler),
          coroutineScope = backgroundScope,
        )
      runCurrent()

      // Toggle off the default capability -> empty set must persist accurately.
      repo1.toggleVolunteerCapability("First Aid & Triage")
      repo1.awaitPendingWrites()
      assertEquals(emptySet<String>(), repo1.volunteerCapabilities.value)

      val repo2 =
        PersistentSessionStateRepository(
          volunteerProfileDao = dao,
          timeProvider = { clock.get() },
          ioDispatcher = StandardTestDispatcher(testScheduler),
          coroutineScope = backgroundScope,
        )
      val restored = repo2.reloadFromStore()
      assertEquals(emptySet<String>(), restored.capabilities)
      assertFalse("First Aid & Triage" in repo2.volunteerCapabilities.value)
      assertNotEquals(VolunteerProfile.DEFAULT_CAPABILITIES, repo2.volunteerCapabilities.value)
    }

  @Test
  fun capabilityCodec_roundTripsSpecialCharactersAndWhitespaceSafely() {
    val rawSet = setOf("First Aid & Triage", "100% Kit", "Line\nBreak", "  Trimmed  ")
    val encoded = VolunteerCapabilityCodec.encode(rawSet)
    val decoded = VolunteerCapabilityCodec.decode(encoded)
    assertEquals(setOf("100% Kit", "First Aid & Triage", "Line\nBreak", "Trimmed"), decoded)
  }

  @Test
  fun volunteerViewModel_reflectsPersistedProfileAndTimestamp() = runTest(mainDispatcher) {
    val clock = AtomicLong(99_000L)
    val dao = FakeVolunteerProfileDao()
    val repo =
      PersistentSessionStateRepository(
        volunteerProfileDao = dao,
        timeProvider = { clock.get() },
        ioDispatcher = mainDispatcher,
        coroutineScope = backgroundScope,
      )
    val viewModel = VolunteerViewModel(repo)
    val collectJob = backgroundScope.launch(mainDispatcher) { viewModel.uiState.collect() }

    viewModel.onAvailabilityChanged(true)
    clock.set(100_000L)
    viewModel.onCapabilityToggled("Mesh Relay Node")
    repo.awaitPendingWrites()

    assertTrue(viewModel.uiState.value.isAvailable)
    assertEquals(setOf("First Aid & Triage", "Mesh Relay Node"), viewModel.uiState.value.selectedCapabilities)
    assertEquals(100_000L, viewModel.uiState.value.lastUpdatedAtEpochMs)
    collectJob.cancel()
  }
}
