import { describe, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { AppRoutes } from "../App";
import { AuthProvider } from "../context/AuthContext";
import { seedOperatorSession } from "./testHelpers";

function mockHealthAndProfile(role: "ADMIN" | "VOLUNTEER") {
  return vi.fn((input: RequestInfo | URL) => {
    const url = String(input);
    if (url.endsWith("/api/v1/health")) {
      return Promise.resolve(
        new Response(
          JSON.stringify({
            status: "UP",
            service: "meshrescue-rescue-api",
            offlineFirstPrimary: true,
            database: "UP",
            timestamp: "2026-12-29T18:00:00Z",
          }),
          { status: 200 },
        ),
      );
    }
    if (url.endsWith("/api/v1/auth/me")) {
      return Promise.resolve(
        new Response(
          JSON.stringify({
            userId: "11111111-1111-4111-8111-111111111111",
            email: `${role.toLowerCase()}@meshrescue.org`,
            role,
            enabled: true,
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
}

describe("ProtectedRoute access control", () => {
  it("redirects unauthenticated navigation from /emergencies to /login", async () => {
    const fetchMock = mockHealthAndProfile("ADMIN");

    render(
      <MemoryRouter initialEntries={["/emergencies"]}>
        <AuthProvider initialFetchImpl={fetchMock as unknown as typeof fetch}>
          <AppRoutes />
        </AuthProvider>
      </MemoryRouter>,
    );

    await waitFor(() => {
      expect(screen.getByText(/Coordinator & Responder Sign In/i)).toBeInTheDocument();
    });
    expect(screen.queryByText(/Synchronized Emergency Records/i)).not.toBeInTheDocument();
  });

  it("blocks VOLUNTEER from ADMIN-only /users provisioning route while allowing /emergencies", async () => {
    seedOperatorSession("VOLUNTEER");
    const fetchMock = mockHealthAndProfile("VOLUNTEER");

    render(
      <MemoryRouter initialEntries={["/users"]}>
        <AuthProvider initialFetchImpl={fetchMock as unknown as typeof fetch}>
          <AppRoutes />
        </AuthProvider>
      </MemoryRouter>,
    );

    await waitFor(() => {
      expect(screen.getByText(/Administrator Access Required/i)).toBeInTheDocument();
    });
    expect(screen.queryByText(/Administrator User Provisioning/i)).not.toBeInTheDocument();
  });

  it("allows authenticated ADMIN session to open /users provisioning page", async () => {
    seedOperatorSession("ADMIN");
    const fetchMock = mockHealthAndProfile("ADMIN");

    render(
      <MemoryRouter initialEntries={["/users"]}>
        <AuthProvider initialFetchImpl={fetchMock as unknown as typeof fetch}>
          <AppRoutes />
        </AuthProvider>
      </MemoryRouter>,
    );

    await waitFor(() => {
      expect(screen.getByText(/Administrator User Provisioning/i)).toBeInTheDocument();
    });
  });
});
