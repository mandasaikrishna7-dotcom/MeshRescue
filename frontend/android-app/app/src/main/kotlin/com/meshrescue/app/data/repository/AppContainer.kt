package com.meshrescue.app.data.repository

import android.content.Context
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

class AppContainer(context: Context) {
  private val database: MeshRescueDatabase by lazy {
    MeshRescueDatabase.getInstance(context)
  }

  private val transactionRunner: DatabaseTransactionRunner by lazy {
    RoomTransactionRunner(database)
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
}
