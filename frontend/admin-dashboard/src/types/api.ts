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

export type AssignmentStatus =
  | "ASSIGNED"
  | "ACCEPTED"
  | "REJECTED"
  | "EN_ROUTE"
  | "ARRIVED"
  | "RESOLVED"
  | "CANCELLED";

export type ResponderVerificationStatus =
  | "UNVERIFIED"
  | "PENDING_VERIFICATION"
  | "VERIFIED"
  | "REVOKED";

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

export interface EmergencyAssignmentSummaryResponse {
  assignmentId: string;
  volunteerUserId: string;
  volunteerEmail: string | null;
  assignmentStatus: AssignmentStatus;
  responderVerified: boolean;
  assignedAt: string;
  updatedAt: string;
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
  activeAssignment?: EmergencyAssignmentSummaryResponse | null;
}

export interface PagedEmergencyResponse {
  content: EmergencyRecordResponse[];
  page: number;
  size: number;
  totalElements: number;
  totalPages: number;
}

export interface ResponseHistoryItemResponse {
  id: string;
  fromStatus: AssignmentStatus | null;
  toStatus: AssignmentStatus;
  note: string | null;
  actorUserId: string;
  occurredAt: string;
  recordedAt: string;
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
  assignmentStatus?: AssignmentStatus | null;
  assignedVolunteerEmail?: string | null;
  assignmentUpdatedAt?: string | null;
  responseHistory?: ResponseHistoryItemResponse[];
}

export interface VolunteerSummaryResponse {
  userId: string;
  email: string;
  enabled: boolean;
  available: boolean;
  capabilities: string;
  verificationStatus: ResponderVerificationStatus;
  activeAssignmentCount: number;
  updatedAt: string;
}

export interface CreateAssignmentRequest {
  emergencyId: string;
  volunteerUserId: string;
  notes?: string;
}

export interface AssignmentResponse {
  id: string;
  emergencyId: string;
  volunteerUserId: string;
  volunteerEmail: string | null;
  assignedByUserId: string;
  assignmentStatus: AssignmentStatus;
  responderVerified: boolean;
  notes: string | null;
  rejectionReason: string | null;
  assignedAt: string;
  respondedAt: string | null;
  updatedAt: string;
  history: ResponseHistoryItemResponse[];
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
