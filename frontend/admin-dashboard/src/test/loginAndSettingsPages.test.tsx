import { describe, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { AuthProvider } from "../context/AuthContext";
import { LoginPage } from "../pages/LoginPage";
import { SettingsPage } from "../pages/SettingsPage";

describe("LoginPage and SettingsPage", () => {
  it("authenticates against POST /api/v1/auth/login on LoginPage and navigates on success", async () => {
    const fetchMock = vi.fn((input: RequestInfo | URL) => {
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
      if (url.endsWith("/api/v1/auth/login")) {
        return Promise.resolve(
          new Response(
            JSON.stringify({
              accessToken: "verified-admin-jwt",
              tokenType: "Bearer",
              expiresInSeconds: 3600,
              expiresAt: new Date(Date.now() + 3600_000).toISOString(),
              userId: "11111111-1111-4111-8111-111111111111",
              email: "dispatch-admin@meshrescue.org",
              role: "ADMIN",
            }),
            { status: 200 },
          ),
        );
      }
      return Promise.resolve(
        new Response(
          JSON.stringify({
            userId: "11111111-1111-4111-8111-111111111111",
            email: "dispatch-admin@meshrescue.org",
            role: "ADMIN",
            enabled: true,
          }),
          { status: 200 },
        ),
      );
    });

    render(
      <MemoryRouter initialEntries={["/login"]}>
        <AuthProvider initialFetchImpl={fetchMock as unknown as typeof fetch}>
          <Routes>
            <Route path="/login" element={<LoginPage />} />
            <Route path="/" element={<div>Dashboard Reached</div>} />
          </Routes>
        </AuthProvider>
      </MemoryRouter>,
    );

    await waitFor(() => {
      expect(screen.getByText("meshrescue-rescue-api")).toBeInTheDocument();
    });

    const user = userEvent.setup();
    await user.type(screen.getByLabelText(/Operator Email/i), "dispatch-admin@meshrescue.org");
    await user.type(screen.getByLabelText(/Password/i), "ValidOperatorPass!1");
    await user.click(screen.getByRole("button", { name: /^Sign in$/i }));

    await waitFor(() => {
      expect(screen.getByText("Dashboard Reached")).toBeInTheDocument();
    });
  });

  it("validates, persists, and probes updated API base URL in SettingsPage", async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(
        JSON.stringify({
          status: "UP",
          service: "meshrescue-rescue-api",
          offlineFirstPrimary: true,
          database: "UP",
          timestamp: "2026-12-29T18:15:00Z",
        }),
        { status: 200 },
      ),
    );

    render(
      <MemoryRouter initialEntries={["/settings"]}>
        <AuthProvider initialFetchImpl={fetchMock as unknown as typeof fetch}>
          <SettingsPage />
        </AuthProvider>
      </MemoryRouter>,
    );

    await waitFor(() => {
      expect(screen.getByText("meshrescue-rescue-api")).toBeInTheDocument();
    });

    const user = userEvent.setup();
    const input = screen.getByLabelText(/Rescue API Base URL/i);
    await user.clear(input);
    await user.type(input, "invalid-url");
    await user.click(screen.getByRole("button", { name: /Save API target/i }));
    expect(screen.getByText(/Enter a valid URL/i)).toBeInTheDocument();

    await user.clear(input);
    await user.type(input, "http://localhost:9090/");
    await user.click(screen.getByRole("button", { name: /Save API target/i }));

    await waitFor(() => {
      expect(fetchMock).toHaveBeenCalledWith(
        "http://localhost:9090/api/v1/health",
        expect.anything(),
      );
    });
    expect(window.localStorage.getItem("meshrescue.admin.apiBaseUrl")).toBe("http://localhost:9090");
  });
});
