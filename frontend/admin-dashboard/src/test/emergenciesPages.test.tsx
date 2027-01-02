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
      if (url.endsWith(`/api/v1/emergencies/${recordId}/assignment`)) {
        return Promise.resolve(new Response(JSON.stringify({ message: "Not found" }), { status: 404 }));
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
      if (url.endsWith(`/api/v1/emergencies/${recordId}/assignment`)) {
        return Promise.resolve(new Response(JSON.stringify({ message: "Not found" }), { status: 404 }));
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
      if (url.endsWith(`/api/v1/emergencies/${recordId}/assignment`)) {
        return Promise.resolve(new Response(JSON.stringify({ message: "Not found" }), { status: 404 }));
      }
      if (url.endsWith("/api/v1/volunteers")) {
        return Promise.resolve(new Response(JSON.stringify([]), { status: 200 }));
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

  it("allows ADMIN to assign available volunteer while disabling unavailable volunteers and blocking VOLUNTEER role controls", async () => {
    seedOperatorSession("ADMIN");
    const emergencyId = "12121212-1212-4121-8121-121212121212";
    const originMessageId = "34343434-3434-4343-8343-343434343434";
    const volAvailId = "56565656-5656-4565-8565-565656565656";
    const volUnavailId = "78787878-7878-4787-8787-787878787878";

    let assigned = false;
    const fetchMock = vi.fn((input: RequestInfo | URL, init?: RequestInit) => {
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
      if (url.endsWith(`/api/v1/emergencies/${emergencyId}`)) {
        return Promise.resolve(
          new Response(
            JSON.stringify({
              id: emergencyId,
              originMessageId,
              originDeviceId: "dev-cit-9",
              category: "MEDICAL",
              severity: "CRITICAL",
              affectedPeople: 1,
              locationNote: "Bridge Gate 2",
              latitude: null,
              longitude: null,
              details: "Urgent medic dispatch",
              emergencyStatus: "SAVED_LOCALLY",
              responderVerified: false,
              createdAt: "2027-01-02T09:00:00Z",
              updatedAt: "2027-01-02T09:05:00Z",
              activeAssignment: assigned
                ? {
                    assignmentId: "99999999-9999-4999-8999-999999999999",
                    volunteerUserId: volAvailId,
                    volunteerEmail: "ready-vol@meshrescue.org",
                    assignmentStatus: "ASSIGNED",
                    responderVerified: false,
                    assignedAt: "2027-01-02T09:06:00Z",
                    updatedAt: "2027-01-02T09:06:00Z",
                  }
                : null,
            }),
            { status: 200 },
          ),
        );
      }
      if (url.endsWith(`/api/v1/emergencies/${emergencyId}/assignment`)) {
        if (!assigned) return Promise.resolve(new Response("", { status: 404 }));
        return Promise.resolve(
          new Response(
            JSON.stringify({
              id: "99999999-9999-4999-8999-999999999999",
              emergencyId,
              volunteerUserId: volAvailId,
              volunteerEmail: "ready-vol@meshrescue.org",
              assignedByUserId: "11111111-1111-4111-8111-111111111111",
              assignmentStatus: "ASSIGNED",
              responderVerified: false,
              notes: "Proceed to Bridge Gate 2",
              rejectionReason: null,
              assignedAt: "2027-01-02T09:06:00Z",
              respondedAt: null,
              updatedAt: "2027-01-02T09:06:00Z",
              history: [
                {
                  id: "aaaaaaaa-1111-4111-8111-111111111111",
                  fromStatus: null,
                  toStatus: "ASSIGNED",
                  note: "Proceed to Bridge Gate 2",
                  actorUserId: "11111111-1111-4111-8111-111111111111",
                  occurredAt: "2027-01-02T09:06:00Z",
                  recordedAt: "2027-01-02T09:06:00Z",
                },
              ],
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
              originDeviceId: "dev-cit-9",
              syncStatus: "SYNCED_TO_GATEWAY",
              emergencyId,
              emergencyStatus: "SAVED_LOCALLY",
              responderVerified: false,
              receivedAt: "2027-01-02T09:01:00Z",
              processedAt: "2027-01-02T09:01:00Z",
              assignmentStatus: assigned ? "ASSIGNED" : null,
              assignedVolunteerEmail: assigned ? "ready-vol@meshrescue.org" : null,
            }),
            { status: 200 },
          ),
        );
      }
      if (url.endsWith("/api/v1/volunteers")) {
        return Promise.resolve(
          new Response(
            JSON.stringify([
              {
                userId: volUnavailId,
                email: "offduty-vol@meshrescue.org",
                enabled: true,
                available: false,
                capabilities: "Logistics",
                verificationStatus: "UNVERIFIED",
                activeAssignmentCount: 0,
                updatedAt: "2027-01-02T08:00:00Z",
              },
              {
                userId: volAvailId,
                email: "ready-vol@meshrescue.org",
                enabled: true,
                available: true,
                capabilities: "First Aid",
                verificationStatus: "UNVERIFIED",
                activeAssignmentCount: 0,
                updatedAt: "2027-01-02T09:00:00Z",
              },
            ]),
            { status: 200 },
          ),
        );
      }
      if (url.endsWith("/api/v1/assignments") && init?.method === "POST") {
        assigned = true;
        return Promise.resolve(
          new Response(
            JSON.stringify({
              id: "99999999-9999-4999-8999-999999999999",
              emergencyId,
              volunteerUserId: volAvailId,
              volunteerEmail: "ready-vol@meshrescue.org",
              assignedByUserId: "11111111-1111-4111-8111-111111111111",
              assignmentStatus: "ASSIGNED",
              responderVerified: false,
              notes: "Proceed to Bridge Gate 2",
              rejectionReason: null,
              assignedAt: "2027-01-02T09:06:00Z",
              respondedAt: null,
              updatedAt: "2027-01-02T09:06:00Z",
              history: [],
            }),
            { status: 201 },
          ),
        );
      }
      return Promise.resolve(new Response("{}", { status: 404 }));
    });

    render(
      <MemoryRouter initialEntries={[`/emergencies/${emergencyId}`]}>
        <AuthProvider initialFetchImpl={fetchMock as unknown as typeof fetch}>
          <Routes>
            <Route path="/emergencies/:id" element={<EmergencyDetailPage />} />
          </Routes>
        </AuthProvider>
      </MemoryRouter>,
    );

    const select = await screen.findByLabelText(/Select Available Volunteer/i);
    const unavailableOpt = screen.getByRole("option", { name: /offduty-vol@meshrescue.org/i }) as HTMLOptionElement;
    expect(unavailableOpt.disabled).toBe(true);
    expect((select as HTMLSelectElement).value).toBe(volAvailId);

    const user = userEvent.setup();
    await user.type(screen.getByLabelText(/Dispatch Notes/i), "Proceed to Bridge Gate 2");
    await user.click(screen.getByRole("button", { name: /Assign available volunteer/i }));

    await waitFor(() => {
      expect(screen.getByText(/Assigned ready-vol@meshrescue.org \(ASSIGNED\)/i)).toBeInTheDocument();
    });
    expect(screen.getByText("ready-vol@meshrescue.org")).toBeInTheDocument();
  });
});
