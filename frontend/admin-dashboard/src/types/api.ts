export type EmergencyCategory = "MEDICAL" | "RESCUE" | "HAZARD" | "SUPPLIES" | "OTHER";

export type EmergencySeverity = "CRITICAL" | "HIGH" | "MODERATE";

export type EmergencyStatus =
  | "SAVED_LOCALLY"
  | "ACKNOWLEDGED"
  | "IN_PROGRESS"
  | "RESOLVED"
  | "CANCELLED";

export type SyncStatus = "SYNCED_TO_GATEWAY" | "REJECTED";

export type UserRole = "CITIZEN" | "VOLUNTEER" | "ADMIN";

export interface HealthResponse {
  status: string;
  service: string;
  offlineFirstPrimary: boolean;
  database?: string;
  timestamp: string;
}

export interface LoginRequest {
  email: string;
  password: string;
}

export interface AuthTokenResponse {
  accessToken: string;
  tokenType: string;
  expiresInSeconds: number;
  expiresAt: string;
  userId: string;
  email: string;
  role: UserRole;
}

export interface UserProfileResponse {
  userId: string | null;
  email: string;
  role: UserRole;
  enabled: boolean;
}

export interface CreateUserRequest {
  email: string;
  password: string;
  role: UserRole;
}

export interface EmergencyRecordResponse {
  id: string;
  originMessageId: string;
  originDeviceId: string;
  category: EmergencyCategory;
  severity: EmergencySeverity;
  affectedPeople: number;
  locationNote: string;
  latitude: number | null;
  longitude: number | null;
  details: string;
  emergencyStatus: EmergencyStatus;
  responderVerified: boolean;
  createdAt: string;
  updatedAt: string;
}

export interface PagedEmergencyResponse {
  content: EmergencyRecordResponse[];
  page: number;
  size: number;
  totalElements: number;
  totalPages: number;
}

export interface SyncStatusResponse {
  messageId: string;
  originDeviceId: string;
  syncStatus: SyncStatus;
  emergencyId: string;
  emergencyStatus: EmergencyStatus;
  responderVerified: boolean;
  receivedAt: string;
  processedAt: string;
}

export interface FieldValidationError {
  field: string;
  message: string;
}

export interface ApiErrorResponse {
  timestamp: string;
  status: number;
  error: string;
  message: string;
  path: string;
  validationErrors?: FieldValidationError[];
}

export interface EmergencyListParams {
  severity?: EmergencySeverity;
  category?: EmergencyCategory;
  status?: EmergencyStatus;
  page?: number;
  size?: number;
}
