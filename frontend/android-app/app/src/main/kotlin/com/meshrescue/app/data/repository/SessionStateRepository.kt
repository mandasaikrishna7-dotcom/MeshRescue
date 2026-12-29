package com.meshrescue.app.data.repository

import com.meshrescue.app.data.local.dao.VolunteerProfileDao
import com.meshrescue.app.data.local.entity.toDomain
import com.meshrescue.app.data.local.entity.toEntity
import com.meshrescue.app.domain.model.UserRole
import com.meshrescue.app.domain.model.VolunteerProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Coordinates Settings role preview (strictly session-only, never persisted or elevated) and
 * volunteer readiness + capabilities (persisted via Room in [PersistentSessionStateRepository]).
 */
interface SessionStateRepository {
  val selectedRole: StateFlow<UserRole>
  val volunteerAvailable: StateFlow<Boolean>
  val volunteerCapabilities: StateFlow<Set<String>>
  val volunteerProfileUpdatedAtEpochMs: StateFlow<Long>

  fun selectRole(role: UserRole)

  fun setVolunteerAvailable(available: Boolean)

  fun toggleVolunteerCapability(capability: String)
}

class InMemorySessionStateRepository(
  private val timeProvider: () -> Long = System::currentTimeMillis,
) : SessionStateRepository {
  private val _selectedRole = MutableStateFlow(UserRole.CITIZEN)
  override val selectedRole: StateFlow<UserRole> = _selectedRole.asStateFlow()

  private val _volunteerAvailable = MutableStateFlow(false)
  override val volunteerAvailable: StateFlow<Boolean> = _volunteerAvailable.asStateFlow()

  private val _volunteerCapabilities = MutableStateFlow(VolunteerProfile.DEFAULT_CAPABILITIES)
  override val volunteerCapabilities: StateFlow<Set<String>> = _volunteerCapabilities.asStateFlow()

  private val _volunteerProfileUpdatedAtEpochMs = MutableStateFlow(0L)
  override val volunteerProfileUpdatedAtEpochMs: StateFlow<Long> =
    _volunteerProfileUpdatedAtEpochMs.asStateFlow()

  override fun selectRole(role: UserRole) {
    _selectedRole.value = role
  }

  override fun setVolunteerAvailable(available: Boolean) {
    _volunteerAvailable.value = available
    _volunteerProfileUpdatedAtEpochMs.value = timeProvider()
  }

  override fun toggleVolunteerCapability(capability: String) {
    _volunteerCapabilities.update { current ->
      if (capability in current) current - capability else current + capability
    }
    _volunteerProfileUpdatedAtEpochMs.value = timeProvider()
  }
}

/**
 * Persists volunteer availability, capabilities, and last-updated timestamp in Room while keeping
 * [selectedRole] strictly in-memory so role previews never persist or become authenticated roles.
 */
class PersistentSessionStateRepository(
  private val volunteerProfileDao: VolunteerProfileDao,
  private val timeProvider: () -> Long = System::currentTimeMillis,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  private val coroutineScope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
) : SessionStateRepository {
  private val stateLock = Any()
  private val writeMutex = Mutex()
  private var localProfile = VolunteerProfile()
  private var hasLocalMutation = false
  private var latestWriteJob: Job? = null

  private val _selectedRole = MutableStateFlow(UserRole.CITIZEN)
  override val selectedRole: StateFlow<UserRole> = _selectedRole.asStateFlow()

  private val _volunteerAvailable = MutableStateFlow(localProfile.isAvailable)
  override val volunteerAvailable: StateFlow<Boolean> = _volunteerAvailable.asStateFlow()

  private val _volunteerCapabilities = MutableStateFlow(localProfile.capabilities)
  override val volunteerCapabilities: StateFlow<Set<String>> = _volunteerCapabilities.asStateFlow()

  private val _volunteerProfileUpdatedAtEpochMs = MutableStateFlow(localProfile.updatedAtEpochMs)
  override val volunteerProfileUpdatedAtEpochMs: StateFlow<Long> =
    _volunteerProfileUpdatedAtEpochMs.asStateFlow()

  init {
    coroutineScope.launch(ioDispatcher) {
      volunteerProfileDao
        .observeProfile()
        .catch { /* Keep latest in-memory snapshot if initial DB read fails. */ }
        .collect { entity ->
          if (entity == null) return@collect
          val persisted = entity.toDomain()
          synchronized(stateLock) {
            if (!hasLocalMutation || persisted.updatedAtEpochMs > localProfile.updatedAtEpochMs) {
              applyProfileLocked(persisted)
            }
          }
        }
    }
  }

  override fun selectRole(role: UserRole) {
    // Role preview in Settings is strictly session-only; never persisted or elevated.
    _selectedRole.value = role
  }

  override fun setVolunteerAvailable(available: Boolean) {
    updateAndPersist { current, now ->
      current.copy(isAvailable = available, updatedAtEpochMs = now)
    }
  }

  override fun toggleVolunteerCapability(capability: String) {
    val trimmed = capability.trim()
    if (trimmed.isEmpty()) return
    updateAndPersist { current, now ->
      val nextCapabilities =
        if (trimmed in current.capabilities) {
          current.capabilities - trimmed
        } else {
          current.capabilities + trimmed
        }
      current.copy(capabilities = nextCapabilities, updatedAtEpochMs = now)
    }
  }

  suspend fun reloadFromStore(): VolunteerProfile {
    awaitPendingWrites()
    val stored =
      withContext(ioDispatcher) {
        volunteerProfileDao.getProfile()?.toDomain()
      }
    if (stored != null) {
      synchronized(stateLock) {
        applyProfileLocked(stored)
      }
    }
    return synchronized(stateLock) { localProfile }
  }

  suspend fun awaitPendingWrites() {
    val job = synchronized(stateLock) { latestWriteJob }
    job?.join()
  }

  private inline fun updateAndPersist(
    transform: (current: VolunteerProfile, nowMs: Long) -> VolunteerProfile,
  ) {
    synchronized(stateLock) {
      hasLocalMutation = true
      val now = timeProvider()
      val updated = transform(localProfile, now)
      applyProfileLocked(updated)
    }
    val job =
      coroutineScope.launch(ioDispatcher) {
        writeMutex.withLock {
          val latestToPersist = synchronized(stateLock) { localProfile }
          try {
            volunteerProfileDao.upsert(latestToPersist.toEntity())
          } catch (cancel: CancellationException) {
            throw cancel
          } catch (_: Exception) {
            // Keep in-memory state responsive if SQLite write encounters a transient error.
          }
        }
      }
    synchronized(stateLock) {
      latestWriteJob = job
    }
  }

  private fun applyProfileLocked(profile: VolunteerProfile) {
    localProfile = profile
    _volunteerAvailable.value = profile.isAvailable
    _volunteerCapabilities.value = profile.capabilities
    _volunteerProfileUpdatedAtEpochMs.value = profile.updatedAtEpochMs
  }
}
