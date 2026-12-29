import { describe, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { AppRoutes } from "../App";
import { AuthProvider } from "../context/AuthContext";
import { makeTestJwt } from "./testHelpers";

describe("ProtectedRoute access control", () => {
  it("redirects unauthenticated navigation from /emergencies to /login", async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(
        JSON.stringify({
          status: "UP",
          service: "meshrescue-rescue-api",
          offlineFirstPrimary: true,
          timestamp: "2026-12-29T18:00:00Z",
        }),
        { status: 200 },
      ),
    );

    render(
      <MemoryRouter initialEntries={["/emergencies"]}>
        <AuthProvider initialFetchImpl={fetchMock as unknown as typeof fetch}>
          <AppRoutes />
        </AuthProvider>
      </MemoryRouter>,
    );

    await waitFor(() => {
      expect(screen.getByText(/Interactive Password Login Endpoint Not Configured/i)).toBeInTheDocument();
    });
    expect(screen.queryByText(/Synchronized Emergency Records/i)).not.toBeInTheDocument();
  });

  it("allows authenticated ADMIN session to open protected emergency list", async () => {
    const token = makeTestJwt({
      sub: "admin-1",
      role: "ADMIN",
      exp: Math.floor(Date.now() / 1000) + 3600,
    });
    window.sessionStorage.setItem("meshrescue.admin.bearerToken", token);

    const fetchMock = vi.fn((input: RequestInfo | URL) => {
      const url = String(input);
      if (url.endsWith("/api/v1/health")) {
        return Promise.resolve(
          new Response(
            JSON.stringify({
              status: "UP",
              service: "meshrescue-rescue-api",
              offlineFirstPrimary: true,
              timestamp: "2026-12-29T18:00:00Z",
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
      <MemoryRouter initialEntries={["/emergencies"]}>
        <AuthProvider initialFetchImpl={fetchMock as unknown as typeof fetch}>
          <AppRoutes />
        </AuthProvider>
      </MemoryRouter>,
    );

    await waitFor(() => {
      expect(screen.getByText(/Synchronized Emergency Records/i)).toBeInTheDocument();
    });
  });
});
