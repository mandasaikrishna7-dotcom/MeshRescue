import { buildApiUrl, getStoredApiBaseUrl } from "../config/runtimeConfig";
import type {
  ApiErrorResponse,
  AssignmentResponse,
  AuthTokenResponse,
  CreateAssignmentRequest,
  CreateUserRequest,
  EmergencyListParams,
  EmergencyRecordResponse,
  HealthResponse,
  LoginRequest,
  PagedEmergencyResponse,
  SyncStatusResponse,
  UserProfileResponse,
  VolunteerSummaryResponse,
} from "../types/api";

export type ApiErrorKind =
  | "unauthorized"
  | "forbidden"
  | "not_found"
  | "conflict"
  | "validation"
  | "server_error"
  | "network"
  | "invalid_response";

export class ApiClientError extends Error {
  readonly kind: ApiErrorKind;
  readonly status: number | null;
  readonly path: string;
  readonly details?: ApiErrorResponse;

  constructor(
    kind: ApiErrorKind,
    message: string,
    status: number | null,
    path: string,
    details?: ApiErrorResponse,
  ) {
    super(message);
    this.name = "ApiClientError";
    this.kind = kind;
    this.status = status;
    this.path = path;
    this.details = details;
  }
}

export interface ApiClientOptions {
  baseUrlProvider?: () => string;
  tokenProvider?: () => string | null;
  onUnauthorized?: () => void;
  fetchImpl?: typeof fetch;
}

function classifyHttpStatus(status: number): ApiErrorKind {
  if (status === 401) return "unauthorized";
  if (status === 403) return "forbidden";
  if (status === 404) return "not_found";
  if (status === 409) return "conflict";
  if (status >= 400 && status < 500) return "validation";
  return "server_error";
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

export class RescueApiClient {
  private readonly baseUrlProvider: () => string;
  private readonly tokenProvider: () => string | null;
  private readonly onUnauthorized?: () => void;
  private readonly fetchImpl: typeof fetch;

  constructor(options: ApiClientOptions = {}) {
    this.baseUrlProvider = options.baseUrlProvider ?? getStoredApiBaseUrl;
    this.tokenProvider = options.tokenProvider ?? (() => null);
    this.onUnauthorized = options.onUnauthorized;
    this.fetchImpl = options.fetchImpl ?? ((input, init) => window.fetch(input, init));
  }

  async getHealth(signal?: AbortSignal): Promise<HealthResponse> {
    return this.request<HealthResponse>("/api/v1/health", {
      method: "GET",
      authenticated: false,
      signal,
    });
  }

  async login(credentials: LoginRequest, signal?: AbortSignal): Promise<AuthTokenResponse> {
    return this.request<AuthTokenResponse>("/api/v1/auth/login", {
      method: "POST",
      authenticated: false,
      body: credentials,
      signal,
    });
  }

  async getCurrentUser(
    signal?: AbortSignal,
    tokenOverride?: string,
  ): Promise<UserProfileResponse> {
    return this.request<UserProfileResponse>("/api/v1/auth/me", {
      method: "GET",
      authenticated: true,
      signal,
      tokenOverride,
    });
  }

  async createUser(
    request: CreateUserRequest,
    signal?: AbortSignal,
  ): Promise<UserProfileResponse> {
    return this.request<UserProfileResponse>("/api/v1/auth/users", {
      method: "POST",
      authenticated: true,
      body: request,
      signal,
    });
  }

  async listEmergencies(
    params: EmergencyListParams = {},
    signal?: AbortSignal,
    tokenOverride?: string,
  ): Promise<PagedEmergencyResponse> {
    const query = new URLSearchParams();
    if (params.severity) query.set("severity", params.severity);
    if (params.category) query.set("category", params.category);
    if (params.status) query.set("status", params.status);
    if (params.page !== undefined) query.set("page", String(params.page));
    if (params.size !== undefined) query.set("size", String(params.size));
    const qs = query.toString();
    const path = qs ? `/api/v1/emergencies?${qs}` : "/api/v1/emergencies";
    return this.request<PagedEmergencyResponse>(path, {
      method: "GET",
      authenticated: true,
      signal,
      tokenOverride,
    });
  }

  async getEmergencyById(id: string, signal?: AbortSignal): Promise<EmergencyRecordResponse> {
    return this.request<EmergencyRecordResponse>(`/api/v1/emergencies/${encodeURIComponent(id)}`, {
      method: "GET",
      authenticated: true,
      signal,
    });
  }

  async getSyncStatus(messageId: string, signal?: AbortSignal): Promise<SyncStatusResponse> {
    return this.request<SyncStatusResponse>(
      `/api/v1/sync/status/${encodeURIComponent(messageId)}`,
      {
        method: "GET",
        authenticated: true,
        signal,
      },
    );
  }

  async listVolunteers(signal?: AbortSignal): Promise<VolunteerSummaryResponse[]> {
    return this.request<VolunteerSummaryResponse[]>("/api/v1/volunteers", {
      method: "GET",
      authenticated: true,
      signal,
    });
  }

  async assignVolunteer(
    request: CreateAssignmentRequest,
    signal?: AbortSignal,
  ): Promise<AssignmentResponse> {
    return this.request<AssignmentResponse>("/api/v1/assignments", {
      method: "POST",
      authenticated: true,
      body: request,
      signal,
    });
  }

  async getEmergencyAssignment(
    emergencyId: string,
    signal?: AbortSignal,
  ): Promise<AssignmentResponse | null> {
    try {
      return await this.request<AssignmentResponse>(
        `/api/v1/emergencies/${encodeURIComponent(emergencyId)}/assignment`,
        {
          method: "GET",
          authenticated: true,
          signal,
        },
      );
    } catch (err) {
      if (err instanceof ApiClientError && err.kind === "not_found") {
        return null;
      }
      throw err;
    }
  }

  private async request<T>(
    path: string,
    options: {
      method: "GET" | "POST";
      authenticated: boolean;
      body?: unknown;
      signal?: AbortSignal;
      tokenOverride?: string;
    },
  ): Promise<T> {
    const url = buildApiUrl(this.baseUrlProvider(), path);
    const headers: Record<string, string> = {
      Accept: "application/json",
    };

    if (options.body !== undefined) {
      headers["Content-Type"] = "application/json";
    }

    if (options.authenticated) {
      const token = (options.tokenOverride ?? this.tokenProvider() ?? "").trim();
      if (!token) {
        throw new ApiClientError(
          "unauthorized",
          "Operator authentication is required for this endpoint.",
          401,
          path,
        );
      }
      headers.Authorization = `Bearer ${token}`;
    }

    let response: Response;
    try {
      response = await this.fetchImpl(url, {
        method: options.method,
        headers,
        body: options.body !== undefined ? JSON.stringify(options.body) : undefined,
        signal: options.signal,
      });
    } catch (error) {
      if (error instanceof DOMException && error.name === "AbortError") {
        throw error;
      }
      const message =
        error instanceof Error && error.message
          ? `Network error contacting backend (${error.message}).`
          : "Unable to reach the MeshRescue backend API.";
      throw new ApiClientError("network", message, null, path);
    }

    const rawBody = await response.text();
    let parsedJson: unknown = null;
    if (rawBody.trim() !== "") {
      try {
        parsedJson = JSON.parse(rawBody);
      } catch {
        if (response.ok) {
          throw new ApiClientError(
            "invalid_response",
            "Backend returned a non-JSON response payload.",
            response.status,
            path,
          );
        }
      }
    }

    if (!response.ok) {
      const kind = classifyHttpStatus(response.status);
      if (kind === "unauthorized" && options.authenticated && !options.tokenOverride) {
        this.onUnauthorized?.();
      }
      const apiError = isRecord(parsedJson)
        ? (parsedJson as unknown as ApiErrorResponse)
        : undefined;
      const fallbackMessage =
        kind === "unauthorized"
          ? "Invalid credentials or expired session (401)."
          : kind === "forbidden"
            ? "Access denied (403). Required operator role missing."
            : kind === "not_found"
              ? "Requested resource was not found on the backend (404)."
              : kind === "conflict"
                ? "Resource conflict reported by backend (409)."
                : `Backend request failed with HTTP ${response.status}.`;
      throw new ApiClientError(
        kind,
        typeof apiError?.message === "string" && apiError.message.trim() !== ""
          ? apiError.message
          : fallbackMessage,
        response.status,
        path,
        apiError,
      );
    }

    if (parsedJson === null) {
      throw new ApiClientError(
        "invalid_response",
        "Backend returned an empty response body.",
        response.status,
        path,
      );
    }

    return parsedJson as T;
  }
}
