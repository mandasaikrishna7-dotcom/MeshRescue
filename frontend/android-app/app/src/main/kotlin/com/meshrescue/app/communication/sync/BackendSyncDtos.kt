package com.meshrescue.app.communication.sync

import kotlinx.serialization.Serializable

@Serializable
data class BackendEmergencySyncRequestDto(
  val originMessageId: String,
  val originDeviceId: String,
  val category: String,
  val severity: String,
  val affectedPeople: Int,
  val locationNote: String? = null,
  val latitude: Double? = null,
  val longitude: Double? = null,
  val details: String,
  val originCreatedAt: String? = null,
)

@Serializable
data class BackendEmergencySyncResponseDto(
  val outcome: String,
  val messageId: String,
  val originDeviceId: String,
  val emergencyId: String? = null,
  val syncStatus: String,
  val emergencyStatus: String? = null,
  val responderVerified: Boolean = false,
  val trustNotice: String? = null,
  val receivedAt: String? = null,
  val processedAt: String? = null,
  val message: String? = null,
)

@Serializable
data class BackendSyncStatusResponseDto(
  val messageId: String,
  val originDeviceId: String,
  val syncStatus: String,
  val emergencyId: String? = null,
  val emergencyStatus: String? = null,
  val responderVerified: Boolean = false,
  val receivedAt: String? = null,
  val processedAt: String? = null,
)

@Serializable
data class BackendApiErrorDto(
  val status: Int? = null,
  val error: String? = null,
  val message: String? = null,
)

@Serializable
data class BackendAuthCredentialsRequestDto(
  val email: String,
  val password: String,
)

@Serializable
data class BackendAuthTokenResponseDto(
  val accessToken: String,
  val tokenType: String,
  val expiresInSeconds: Long,
  val expiresAt: String,
  val userId: String,
  val email: String,
  val role: String,
)

@Serializable
data class BackendHealthResponseDto(
  val status: String,
  val service: String,
  val offlineFirstPrimary: Boolean = true,
  val database: String? = null,
  val timestamp: String? = null,
)
