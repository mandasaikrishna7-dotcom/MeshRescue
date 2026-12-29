import { describe, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { AuthProvider } from "../context/AuthContext";
import { LoginPage } from "../pages/LoginPage";
import { SettingsPage } from "../pages/SettingsPage";
import { makeTestJwt } from "./testHelpers";

describe("LoginPage and SettingsPage", () => {
  it("clearly communicates missing password auth endpoint and verifies token submission on LoginPage", async () => {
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
          JSON.stringify({ content: [], page: 0, size: 1, totalElements: 0, totalPages: 0 }),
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

    expect(
      screen.getByText(/Interactive Password Login Endpoint Not Configured/i),
    ).toBeInTheDocument();
    await waitFor(() => {
      expect(screen.getByText("meshrescue-rescue-api")).toBeInTheDocument();
    });

    const user = userEvent.setup();
    const validToken = makeTestJwt({
      sub: "dispatch-admin",
      role: "ADMIN",
      exp: Math.floor(Date.now() / 1000) + 3600,
    });
    await user.type(screen.getByLabelText(/Signed Operator Bearer JWT/i), validToken);
    await user.click(screen.getByRole("button", { name: /Verify token & open dashboard/i }));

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
