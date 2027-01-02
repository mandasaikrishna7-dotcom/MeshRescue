import { describe, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { AuthProvider } from "../context/AuthContext";
import { EmergenciesListPage } from "../pages/EmergenciesListPage";
import { EmergencyDetailPage } from "../pages/EmergencyDetailPage";
import { seedOperatorSession } from "./testHelpers";

describe("EmergenciesListPage and EmergencyDetailPage", () => {
  it("applies severity and category filters to GET /api/v1/emergencies", async () => {
    seedOperatorSession("VOLUNTEER");

    const fetchMock = vi.fn((input: RequestInfo | URL) => {
      const url = String(input);
      if (url.endsWith("/api/v1/auth/me")) {
        return Promise.resolve(
          new Response(
            JSON.stringify({
              userId: "11111111-1111-4111-8111-111111111111",
              email: "volunteer@meshrescue.org",
              role: "VOLUNTEER",
              enabled: true,
            }),
            { status: 200 },
          ),
        );
      }
      if (url.includes("severity=HIGH")) {
        return Promise.resolve(
          new Response(
            JSON.stringify({
              content: [
                {
                  id: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                  originMessageId: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                  originDeviceId: "dev-9",
                  category: "HAZARD",
                  severity: "HIGH",
                  affectedPeople: 8,
                  locationNote: "Substation North",
                  latitude: null,
                  longitude: null,
                  details: "Downed power lines blocking avenue",
                  emergencyStatus: "ACKNOWLEDGED",
                  responderVerified: false,
                  createdAt: "2026-12-29T17:00:00Z",
                  updatedAt: "2026-12-29T17:10:00Z",
                },
              ],
              page: 0,
              size: 20,
              totalElements: 1,
              totalPages: 1,
            }),
            { status: 200 },
          ),
        );
      }
      return Promise.resolve(
        new Response(
          JSON.stringify({ content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 }),
          { status: 200 },
        ),
      );
    });

    render(
      <MemoryRouter>
        <AuthProvider initialFetchImpl={fetchMock as unknown as typeof fetch}>
          <EmergenciesListPage />
        </AuthProvider>
      </MemoryRouter>,
    );

    await waitFor(() => {
      expect(screen.getByText(/No matching emergency records/i)).toBeInTheDocument();
    });

    const user = userEvent.setup();
    await user.selectOptions(screen.getByLabelText("Severity"), "HIGH");

    await waitFor(() => {
      expect(screen.getByText("Substation North")).toBeInTheDocument();
    });
    expect(screen.getByText("1 matching records")).toBeInTheDocument();
  });

  it("loads EmergencyRecordResponse and SyncStatusResponse on EmergencyDetailPage", async () => {
    seedOperatorSession("ADMIN");

    const recordId = "cccccccc-cccc-4ccc-8ccc-cccccccccccc";
    const originMessageId = "dddddddd-dddd-4ddd-8ddd-dddddddddddd";

    const fetchMock = vi.fn((input: RequestInfo | URL) => {
      const url = String(input);
      if (url.endsWith(`/api/v1/emergencies/${recordId}`)) {
        return Promise.resolve(
          new Response(
            JSON.stringify({
              id: recordId,
              originMessageId,
              originDeviceId: "pixel-device-42",
              category: "RESCUE",
              severity: "CRITICAL",
              affectedPeople: 3,
              locationNote: "East Canal Gate",
              latitude: 13.04,
              longitude: 80.23,
              details: "Water rising inside ground floor apartment",
              emergencyStatus: "SAVED_LOCALLY",
              responderVerified: false,
              createdAt: "2026-12-29T16:40:00Z",
              updatedAt: "2026-12-29T16:45:00Z",
            }),
            { status: 200 },
          ),
        );
      }
      if (url.endsWith(`/api/v1/sync/status/${originMessageId}`)) {
        return Promise.resolve(
          new Response(
            JSON.stringify({
              messageId: originMessageId,
              originDeviceId: "pixel-device-42",
              syncStatus: "SYNCED_TO_GATEWAY",
              emergencyId: recordId,
              emergencyStatus: "SAVED_LOCALLY",
              responderVerified: false,
              receivedAt: "2026-12-29T16:44:00Z",
              processedAt: "2026-12-29T16:45:00Z",
            }),
            { status: 200 },
          ),
        );
      }
      return Promise.resolve(
        new Response(JSON.stringify({ content: [], page: 0, size: 1, totalElements: 0, totalPages: 0 }), {
          status: 200,
        }),
      );
    });

    render(
      <MemoryRouter initialEntries={[`/emergencies/${recordId}`]}>
        <AuthProvider initialFetchImpl={fetchMock as unknown as typeof fetch}>
          <Routes>
            <Route path="/emergencies/:id" element={<EmergencyDetailPage />} />
          </Routes>
        </AuthProvider>
      </MemoryRouter>,
    );

    await waitFor(() => {
      expect(screen.getByText("East Canal Gate")).toBeInTheDocument();
    });
    expect(screen.getByText("Water rising inside ground floor apartment")).toBeInTheDocument();
    expect(screen.getByText(/Unverified Responder Status/i)).toBeInTheDocument();
    await waitFor(() => {
      expect(screen.getAllByText("SYNCED_TO_GATEWAY").length).toBeGreaterThanOrEqual(1);
    });
  });

  it("navigates from synced emergency list row to EmergencyDetailPage and displays details", async () => {
    seedOperatorSession("ADMIN");
    const recordId = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee";
    const originMessageId = "ffffffff-ffff-4fff-8fff-ffffffffffff";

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
      if (url.endsWith(`/api/v1/emergencies/${recordId}`)) {
        return Promise.resolve(
          new Response(
            JSON.stringify({
              id: recordId,
              originMessageId,
              originDeviceId: "android-citizen-01",
              category: "MEDICAL",
              severity: "CRITICAL",
              affectedPeople: 2,
              locationNote: "Sector 12 Clinic",
              latitude: null,
              longitude: null,
              details: "Insulin and trauma dressings urgent",
              emergencyStatus: "SAVED_LOCALLY",
              responderVerified: false,
              createdAt: "2027-01-02T00:00:00Z",
              updatedAt: "2027-01-02T00:00:05Z",
            }),
            { status: 200 },
          ),
        );
      }
      if (url.endsWith(`/api/v1/sync/status/${originMessageId}`)) {
        return Promise.resolve(
          new Response(
            JSON.stringify({
              messageId: originMessageId,
              originDeviceId: "android-citizen-01",
              syncStatus: "SYNCED_TO_GATEWAY",
              emergencyId: recordId,
              emergencyStatus: "SAVED_LOCALLY",
              responderVerified: false,
              receivedAt: "2027-01-02T00:00:04Z",
              processedAt: "2027-01-02T00:00:05Z",
            }),
            { status: 200 },
          ),
        );
      }
      return Promise.resolve(
        new Response(
          JSON.stringify({
            content: [
              {
                id: recordId,
                originMessageId,
                originDeviceId: "android-citizen-01",
                category: "MEDICAL",
                severity: "CRITICAL",
                affectedPeople: 2,
                locationNote: "Sector 12 Clinic",
                latitude: null,
                longitude: null,
                details: "Insulin and trauma dressings urgent",
                emergencyStatus: "SAVED_LOCALLY",
                responderVerified: false,
                createdAt: "2027-01-02T00:00:00Z",
                updatedAt: "2027-01-02T00:00:05Z",
              },
            ],
            page: 0,
            size: 20,
            totalElements: 1,
            totalPages: 1,
          }),
          { status: 200 },
        ),
      );
    });

    render(
      <MemoryRouter initialEntries={["/emergencies"]}>
        <AuthProvider initialFetchImpl={fetchMock as unknown as typeof fetch}>
          <Routes>
            <Route path="/emergencies" element={<EmergenciesListPage />} />
            <Route path="/emergencies/:id" element={<EmergencyDetailPage />} />
          </Routes>
        </AuthProvider>
      </MemoryRouter>,
    );

    await waitFor(() => {
      expect(screen.getByText("Sector 12 Clinic")).toBeInTheDocument();
    });
    const user = userEvent.setup();
    await user.click(screen.getByRole("link", { name: /^View$/i }));

    await waitFor(() => {
      expect(screen.getByText("Insulin and trauma dressings urgent")).toBeInTheDocument();
    });
    expect(screen.getAllByText("SYNCED_TO_GATEWAY").length).toBeGreaterThanOrEqual(1);
  });
});
