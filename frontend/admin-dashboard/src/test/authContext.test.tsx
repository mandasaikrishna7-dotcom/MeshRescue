import { describe, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import React from "react";
import { AuthProvider, useAuth } from "../context/AuthContext";
import { isSessionExpired, loadStoredSession } from "../services/authService";
import { seedOperatorSession } from "./testHelpers";

const AuthProbe: React.FC = () => {
  const { isAuthenticated, session, sessionNotice, loginWithCredentials, signOut } = useAuth();
  const [lastError, setLastError] = React.useState<string>("");

  return (
    <div>
      <div data-testid="auth-state">{isAuthenticated ? "authenticated" : "anonymous"}</div>
      <div data-testid="auth-email">{session?.email ?? "none"}</div>
      <div data-testid="auth-role">{session?.role ?? "none"}</div>
      <div data-testid="auth-error">{lastError}</div>
      <div data-testid="session-notice">{sessionNotice ?? ""}</div>
      <button
        type="button"
        onClick={async () => {
          const res = await loginWithCredentials("admin@meshrescue.org", "StrongPassword!1");
          setLastError(res.error ?? "");
        }}
      >
        LoginValid
      </button>
      <button
        type="button"
        onClick={async () => {
          const res = await loginWithCredentials("admin@meshrescue.org", "wrong-pass");
          setLastError(res.error ?? "");
        }}
      >
        LoginInvalid
      </button>
      <button type="button" onClick={() => signOut()}>
        SignOut
      </button>
    </div>
  );
};

describe("authService and AuthContext", () => {
  it("clears expired sessions automatically when loading from sessionStorage", () => {
    const expired = seedOperatorSession("ADMIN", { expiresAtMs: 1000 });
    expect(isSessionExpired(expired, 2000)).toBe(true);
    expect(loadStoredSession(2000)).toBeNull();
    expect(window.sessionStorage.getItem("meshrescue.admin.session")).toBeNull();
  });

  it("authenticates against POST /api/v1/auth/login and clears session on signOut", async () => {
    const fetchMock = vi.fn((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.endsWith("/api/v1/auth/login")) {
        const body = JSON.parse(String(init?.body ?? "{}")) as { password?: string };
        if (body.password === "StrongPassword!1") {
          return Promise.resolve(
            new Response(
              JSON.stringify({
                accessToken: "signed-jwt-from-backend",
                tokenType: "Bearer",
                expiresInSeconds: 3600,
                expiresAt: new Date(Date.now() + 3600_000).toISOString(),
                userId: "11111111-1111-4111-8111-111111111111",
                email: "admin@meshrescue.org",
                role: "ADMIN",
              }),
              { status: 200 },
            ),
          );
        }
        return Promise.resolve(
          new Response(JSON.stringify({ message: "Invalid email or password" }), { status: 401 }),
        );
      }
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
    });

    render(
      <AuthProvider initialFetchImpl={fetchMock as unknown as typeof fetch}>
        <AuthProbe />
      </AuthProvider>,
    );

    const user = userEvent.setup();
    await user.click(screen.getByRole("button", { name: "LoginInvalid" }));
    await waitFor(() => {
      expect(screen.getByTestId("auth-error")).toHaveTextContent("Invalid email or password");
    });
    expect(screen.getByTestId("auth-state")).toHaveTextContent("anonymous");

    await user.click(screen.getByRole("button", { name: "LoginValid" }));
    await waitFor(() => {
      expect(screen.getByTestId("auth-state")).toHaveTextContent("authenticated");
    });
    expect(screen.getByTestId("auth-email")).toHaveTextContent("admin@meshrescue.org");
    expect(screen.getByTestId("auth-role")).toHaveTextContent("ADMIN");

    await user.click(screen.getByRole("button", { name: "SignOut" }));
    expect(screen.getByTestId("auth-state")).toHaveTextContent("anonymous");
    expect(window.sessionStorage.getItem("meshrescue.admin.session")).toBeNull();
  });

  it("rejects CITIZEN login attempts from entering the admin dashboard", async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(
        JSON.stringify({
          accessToken: "citizen-jwt",
          tokenType: "Bearer",
          expiresInSeconds: 3600,
          expiresAt: new Date(Date.now() + 3600_000).toISOString(),
          userId: "22222222-2222-4222-8222-222222222222",
          email: "citizen@meshrescue.org",
          role: "CITIZEN",
        }),
        { status: 200 },
      ),
    );

    render(
      <AuthProvider initialFetchImpl={fetchMock as unknown as typeof fetch}>
        <AuthProbe />
      </AuthProvider>,
    );

    const user = userEvent.setup();
    await user.click(screen.getByRole("button", { name: "LoginValid" }));

    await waitFor(() => {
      expect(screen.getByTestId("auth-error")).toHaveTextContent("VOLUNTEER or ADMIN access is required");
    });
    expect(screen.getByTestId("auth-state")).toHaveTextContent("anonymous");
  });
});
