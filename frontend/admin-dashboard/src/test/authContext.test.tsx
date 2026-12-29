import { describe, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import React from "react";
import { AuthProvider, useAuth } from "../context/AuthContext";
import { inspectJwtToken } from "../services/authService";
import { makeTestJwt } from "./testHelpers";

const AuthProbe: React.FC = () => {
  const { isAuthenticated, session, verifyAndSignInWithToken, signOut } = useAuth();
  const [lastError, setLastError] = React.useState<string>("");

  return (
    <div>
      <div data-testid="auth-state">{isAuthenticated ? "authenticated" : "anonymous"}</div>
      <div data-testid="auth-subject">{session?.claims.subject ?? "none"}</div>
      <div data-testid="auth-error">{lastError}</div>
      <button
        type="button"
        onClick={async () => {
          const res = await verifyAndSignInWithToken(
            makeTestJwt({
              sub: "operator-1",
              role: "ADMIN",
              exp: Math.floor(Date.now() / 1000) + 3600,
            }),
          );
          setLastError(res.error ?? "");
        }}
      >
        SignInValid
      </button>
      <button
        type="button"
        onClick={async () => {
          const res = await verifyAndSignInWithToken("not-a-jwt");
          setLastError(res.error ?? "");
        }}
      >
        SignInInvalid
      </button>
      <button type="button" onClick={() => signOut()}>
        SignOut
      </button>
    </div>
  );
};

describe("authService and AuthContext", () => {
  it("inspects JWT format and rejects expired or malformed tokens without inventing secrets", () => {
    expect(inspectJwtToken("").validFormat).toBe(false);
    expect(inspectJwtToken("abc.def").validFormat).toBe(false);

    const expiredJwt = makeTestJwt({ sub: "op", role: "ADMIN", exp: 1000 });
    const inspected = inspectJwtToken(expiredJwt, 2_000_000);
    expect(inspected.validFormat).toBe(true);
    expect(inspected.claims?.expiredByClientClock).toBe(true);
  });

  it("verifies operator token against backend before granting session and clears on signOut", async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(JSON.stringify({ content: [], page: 0, size: 1, totalElements: 0, totalPages: 0 }), {
        status: 200,
      }),
    );

    render(
      <AuthProvider initialFetchImpl={fetchMock as unknown as typeof fetch}>
        <AuthProbe />
      </AuthProvider>,
    );

    expect(screen.getByTestId("auth-state")).toHaveTextContent("anonymous");

    const user = userEvent.setup();
    await user.click(screen.getByRole("button", { name: "SignInInvalid" }));
    expect(screen.getByTestId("auth-error")).toHaveTextContent("three-segment JWT");
    expect(screen.getByTestId("auth-state")).toHaveTextContent("anonymous");

    await user.click(screen.getByRole("button", { name: "SignInValid" }));
    await waitFor(() => {
      expect(screen.getByTestId("auth-state")).toHaveTextContent("authenticated");
    });
    expect(screen.getByTestId("auth-subject")).toHaveTextContent("operator-1");
    expect(window.sessionStorage.getItem("meshrescue.admin.bearerToken")).toBeTruthy();

    await user.click(screen.getByRole("button", { name: "SignOut" }));
    expect(screen.getByTestId("auth-state")).toHaveTextContent("anonymous");
    expect(window.sessionStorage.getItem("meshrescue.admin.bearerToken")).toBeNull();
  });

  it("rejects bearer tokens when backend returns 403 Forbidden", async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(JSON.stringify({ message: "Insufficient permissions" }), { status: 403 }),
    );

    render(
      <AuthProvider initialFetchImpl={fetchMock as unknown as typeof fetch}>
        <AuthProbe />
      </AuthProvider>,
    );

    const user = userEvent.setup();
    await user.click(screen.getByRole("button", { name: "SignInValid" }));

    await waitFor(() => {
      expect(screen.getByTestId("auth-error")).toHaveTextContent("Insufficient permissions");
    });
    expect(screen.getByTestId("auth-state")).toHaveTextContent("anonymous");
  });
});
