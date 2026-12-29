import { describe, expect, it, vi } from "vitest";
import { buildApiUrl, validateApiBaseUrl } from "../config/runtimeConfig";
import { ApiClientError, RescueApiClient } from "../services/apiClient";

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

describe("runtimeConfig and RescueApiClient", () => {
  it("validates and normalizes API base URLs", () => {
    expect(validateApiBaseUrl("")).toEqual({ valid: true, normalized: "" });
    expect(validateApiBaseUrl("http://localhost:8080/")).toEqual({
      valid: true,
      normalized: "http://localhost:8080",
    });
    expect(validateApiBaseUrl("ftp://invalid.host").valid).toBe(false);
    expect(validateApiBaseUrl("not a url").valid).toBe(false);
    expect(buildApiUrl("http://localhost:8080/", "/api/v1/health")).toBe(
      "http://localhost:8080/api/v1/health",
    );
    expect(buildApiUrl("", "/api/v1/health")).toBe("/api/v1/health");
  });

  it("queries GET /api/v1/health without requiring a bearer token", async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      jsonResponse({
        status: "UP",
        service: "meshrescue-rescue-api",
        offlineFirstPrimary: true,
        timestamp: "2026-12-29T18:00:00Z",
      }),
    );

    const client = new RescueApiClient({
      baseUrlProvider: () => "http://localhost:8080",
      fetchImpl: fetchMock as unknown as typeof fetch,
    });

    const health = await client.getHealth();
    expect(health.status).toBe("UP");
    expect(health.offlineFirstPrimary).toBe(true);
    expect(fetchMock).toHaveBeenCalledWith(
      "http://localhost:8080/api/v1/health",
      expect.objectContaining({
        method: "GET",
      }),
    );
    const callInit = fetchMock.mock.calls[0][1] as RequestInit;
    expect((callInit.headers as Record<string, string>).Authorization).toBeUndefined();
  });

  it("maps emergency filters to query params and passes Bearer auth header", async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      jsonResponse({
        content: [],
        page: 1,
        size: 10,
        totalElements: 0,
        totalPages: 0,
      }),
    );

    const client = new RescueApiClient({
      baseUrlProvider: () => "",
      tokenProvider: () => "header.payload.sig",
      fetchImpl: fetchMock as unknown as typeof fetch,
    });

    await client.listEmergencies({
      severity: "CRITICAL",
      category: "MEDICAL",
      status: "IN_PROGRESS",
      page: 1,
      size: 10,
    });

    expect(fetchMock).toHaveBeenCalledWith(
      "/api/v1/emergencies?severity=CRITICAL&category=MEDICAL&status=IN_PROGRESS&page=1&size=10",
      expect.objectContaining({
        headers: expect.objectContaining({
          Authorization: "Bearer header.payload.sig",
        }),
      }),
    );
  });

  it("invokes onUnauthorized on 401 and preserves backend error payloads", async () => {
    const onUnauthorized = vi.fn();
    const fetchMock = vi.fn().mockResolvedValue(
      jsonResponse(
        {
          timestamp: "2026-12-29T18:00:00Z",
          status: 401,
          error: "Unauthorized",
          message: "Authentication required",
          path: "/api/v1/emergencies",
          validationErrors: [],
        },
        401,
      ),
    );

    const client = new RescueApiClient({
      baseUrlProvider: () => "",
      tokenProvider: () => "expired.jwt.token",
      onUnauthorized,
      fetchImpl: fetchMock as unknown as typeof fetch,
    });

    await expect(client.listEmergencies()).rejects.toMatchObject({
      kind: "unauthorized",
      status: 401,
      message: "Authentication required",
    });
    expect(onUnauthorized).toHaveBeenCalledTimes(1);
  });

  it("classifies 403 and network errors accurately", async () => {
    const forbiddenClient = new RescueApiClient({
      tokenProvider: () => "citizen.jwt.token",
      fetchImpl: vi
        .fn()
        .mockImplementation(() =>
          Promise.resolve(jsonResponse({ message: "Forbidden" }, 403)),
        ) as unknown as typeof fetch,
    });
    await expect(forbiddenClient.getEmergencyById("abc")).rejects.toBeInstanceOf(ApiClientError);
    await expect(forbiddenClient.getEmergencyById("abc")).rejects.toMatchObject({
      kind: "forbidden",
      status: 403,
    });

    const networkClient = new RescueApiClient({
      tokenProvider: () => "admin.jwt.token",
      fetchImpl: vi.fn().mockRejectedValue(new TypeError("Failed to fetch")) as unknown as typeof fetch,
    });
    await expect(networkClient.getSyncStatus("msg-1")).rejects.toMatchObject({
      kind: "network",
      status: null,
    });
  });
});
