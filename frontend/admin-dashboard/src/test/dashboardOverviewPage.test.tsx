import { describe, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { AuthProvider } from "../context/AuthContext";
import { DashboardOverviewPage } from "../pages/DashboardOverviewPage";
import { seedOperatorSession } from "./testHelpers";

describe("DashboardOverviewPage", () => {
  it("renders metrics exclusively from backend API responses and zero fake emergencies", async () => {
    seedOperatorSession("ADMIN");

    const fetchMock = vi.fn((input: RequestInfo | URL) => {
      const url = String(input);
      if (url.endsWith("/api/v1/auth/me")) {
        return Promise.resolve(
          new Response(
            JSON.stringify({
              userId: "11111111-1111-4111-8111-111111111111",
              email: "admin@meshrescue.org",
              role: "ADMIN",
              enabled: true,
            }),
            { status: 200 },
          ),
        );
      }
      if (url.endsWith("/api/v1/health")) {
        return Promise.resolve(
          new Response(
            JSON.stringify({
              status: "UP",
              service: "meshrescue-rescue-api",
              offlineFirstPrimary: true,
              timestamp: "2026-12-29T18:05:00Z",
            }),
            { status: 200 },
          ),
        );
      }
      if (url.includes("severity=CRITICAL")) {
        return Promise.resolve(
          new Response(JSON.stringify({ content: [], page: 0, size: 1, totalElements: 3, totalPages: 3 }), {
            status: 200,
          }),
        );
      }
      if (url.includes("status=IN_PROGRESS")) {
        return Promise.resolve(
          new Response(JSON.stringify({ content: [], page: 0, size: 1, totalElements: 2, totalPages: 2 }), {
            status: 200,
          }),
        );
      }
      if (url.includes("status=RESOLVED")) {
        return Promise.resolve(
          new Response(JSON.stringify({ content: [], page: 0, size: 1, totalElements: 7, totalPages: 7 }), {
            status: 200,
          }),
        );
      }
      return Promise.resolve(
        new Response(
          JSON.stringify({
            content: [
              {
                id: "11111111-1111-4111-8111-111111111111",
                originMessageId: "22222222-2222-4222-8222-222222222222",
                originDeviceId: "dev-1",
                category: "MEDICAL",
                severity: "CRITICAL",
                affectedPeople: 4,
                locationNote: "Sector 7 Bridge",
                latitude: 12.91,
                longitude: 77.61,
                details: "Medical evacuation needed",
                emergencyStatus: "SAVED_LOCALLY",
                responderVerified: false,
                createdAt: "2026-12-29T17:50:00Z",
                updatedAt: "2026-12-29T18:00:00Z",
              },
            ],
            page: 0,
            size: 10,
            totalElements: 12,
            totalPages: 2,
          }),
          { status: 200 },
        ),
      );
    });

    render(
      <MemoryRouter>
        <AuthProvider initialFetchImpl={fetchMock as unknown as typeof fetch}>
          <DashboardOverviewPage />
        </AuthProvider>
      </MemoryRouter>,
    );

    await waitFor(() => {
      expect(screen.getByText("Sector 7 Bridge")).toBeInTheDocument();
    });
    expect(screen.getByLabelText("Total Synced Emergencies")).toHaveTextContent("12");
    expect(screen.getByLabelText("Critical Severity")).toHaveTextContent("3");
    expect(screen.getByLabelText("In Progress")).toHaveTextContent("2");
    expect(screen.getByLabelText("Resolved")).toHaveTextContent("7");
    expect(screen.getByText("Gateway Receipt Only (Unverified)")).toBeInTheDocument();
  });

  it("shows honest Unavailable metrics when backend endpoints fail instead of zeroed fake numbers", async () => {
    seedOperatorSession("ADMIN");

    const fetchMock = vi.fn().mockRejectedValue(new TypeError("Connection refused"));

    render(
      <MemoryRouter>
        <AuthProvider initialFetchImpl={fetchMock as unknown as typeof fetch}>
          <DashboardOverviewPage />
        </AuthProvider>
      </MemoryRouter>,
    );

    await waitFor(() => {
      expect(screen.getByLabelText("Gateway Health")).toHaveTextContent("Unavailable");
    });
    expect(screen.getByLabelText("Total Synced Emergencies")).toHaveTextContent("Unavailable");
    expect(screen.getByLabelText("Critical Severity")).toHaveTextContent("Unavailable");
  });
});
