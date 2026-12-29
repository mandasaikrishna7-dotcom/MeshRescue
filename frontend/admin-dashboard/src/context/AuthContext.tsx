import React, { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState } from "react";
import { getStoredApiBaseUrl, setStoredApiBaseUrl } from "../config/runtimeConfig";
import { ApiClientError, RescueApiClient } from "../services/apiClient";
import {
  applyVerifiedProfile,
  clearStoredSession,
  isDashboardAuthorizedRole,
  isSessionExpired,
  loadStoredSession,
  saveStoredSession,
  sessionFromAuthResponse,
  type OperatorSession,
} from "../services/authService";

export interface AuthActionResult {
  ok: boolean;
  error?: string;
}

export interface AuthContextValue {
  session: OperatorSession | null;
  isAuthenticated: boolean;
  isAuthenticating: boolean;
  sessionNotice: string | null;
  apiBaseUrl: string;
  apiClient: RescueApiClient;
  updateApiBaseUrl: (raw: string) => { valid: boolean; normalized: string; error?: string };
  loginWithCredentials: (email: string, password: string) => Promise<AuthActionResult>;
  signOut: (notice?: string) => void;
  clearNotice: () => void;
}

const AuthContext = createContext<AuthContextValue | null>(null);

export const AuthProvider: React.FC<{
  children: React.ReactNode;
  initialFetchImpl?: typeof fetch;
}> = ({ children, initialFetchImpl }) => {
  const [apiBaseUrl, setApiBaseUrl] = useState<string>(() => getStoredApiBaseUrl());
  const [session, setSession] = useState<OperatorSession | null>(() => loadStoredSession());
  const [isAuthenticating, setIsAuthenticating] = useState(false);
  const [sessionNotice, setSessionNotice] = useState<string | null>(null);

  const tokenRef = useRef<string | null>(session?.accessToken ?? null);
  tokenRef.current = session?.accessToken ?? null;

  const baseUrlRef = useRef<string>(apiBaseUrl);
  baseUrlRef.current = apiBaseUrl;

  const signOut = useCallback((notice?: string) => {
    clearStoredSession();
    tokenRef.current = null;
    setSession(null);
    setSessionNotice(notice ?? null);
  }, []);

  const handleUnauthorized = useCallback(() => {
    if (tokenRef.current) {
      signOut("Your backend session expired or was rejected (401). Please sign in again.");
    }
  }, [signOut]);

  const apiClient = useMemo(
    () =>
      new RescueApiClient({
        baseUrlProvider: () => baseUrlRef.current,
        tokenProvider: () => tokenRef.current,
        onUnauthorized: handleUnauthorized,
        fetchImpl: initialFetchImpl,
      }),
    [handleUnauthorized, initialFetchImpl],
  );

  // Revalidate restored session against GET /api/v1/auth/me on mount.
  useEffect(() => {
    if (!session) return;
    const restoredToken = session.accessToken;
    const controller = new AbortController();

    apiClient
      .getCurrentUser(controller.signal, restoredToken)
      .then((profile) => {
        if (controller.signal.aborted) return;
        if (!profile.enabled || !isDashboardAuthorizedRole(profile.role)) {
          signOut("Account lacks operations dashboard authorization.");
          return;
        }
        setSession((prev) => {
          if (!prev || prev.accessToken !== restoredToken) return prev;
          const updated = applyVerifiedProfile(prev, profile);
          saveStoredSession(updated);
          return updated;
        });
      })
      .catch((error: unknown) => {
        if (error instanceof DOMException && error.name === "AbortError") {
          return;
        }
        if (
          error instanceof ApiClientError &&
          (error.kind === "unauthorized" || error.kind === "forbidden")
        ) {
          signOut(error.message);
        }
      });

    return () => controller.abort();
    // Run only when restored token changes on initial mount or login.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [apiClient, session?.accessToken]);

  // Automatically clear session when token expiry timestamp arrives.
  useEffect(() => {
    if (!session) return;
    if (isSessionExpired(session)) {
      signOut("Your operator JWT expired. Sign in again to continue.");
      return;
    }
    const remainingMs = Math.max(0, session.expiresAtMs - Date.now());
    const timer = window.setTimeout(() => {
      signOut("Your operator JWT expired. Sign in again to continue.");
    }, remainingMs);
    return () => window.clearTimeout(timer);
  }, [session, signOut]);

  const updateApiBaseUrl = useCallback((raw: string) => {
    const result = setStoredApiBaseUrl(raw);
    if (result.valid) {
      baseUrlRef.current = result.normalized;
      setApiBaseUrl(result.normalized);
    }
    return result;
  }, []);

  const loginWithCredentials = useCallback(
    async (email: string, password: string): Promise<AuthActionResult> => {
      const trimmedEmail = email.trim();
      if (!trimmedEmail || !password) {
        return { ok: false, error: "Email and password are required." };
      }

      setIsAuthenticating(true);
      setSessionNotice(null);
      try {
        const tokenResponse = await apiClient.login({ email: trimmedEmail, password });
        if (!isDashboardAuthorizedRole(tokenResponse.role)) {
          return {
            ok: false,
            error: `Role ${tokenResponse.role} is not permitted in the Admin Dashboard. VOLUNTEER or ADMIN access is required.`,
          };
        }
        const nextSession = sessionFromAuthResponse(tokenResponse);
        saveStoredSession(nextSession);
        tokenRef.current = nextSession.accessToken;
        setSession(nextSession);
        return { ok: true };
      } catch (error: unknown) {
        const message =
          error instanceof ApiClientError
            ? error.message
            : "Authentication failed contacting MeshRescue backend.";
        return { ok: false, error: message };
      } finally {
        setIsAuthenticating(false);
      }
    },
    [apiClient],
  );

  const clearNotice = useCallback(() => setSessionNotice(null), []);

  const value = useMemo<AuthContextValue>(
    () => ({
      session,
      isAuthenticated: session !== null && !isSessionExpired(session),
      isAuthenticating,
      sessionNotice,
      apiBaseUrl,
      apiClient,
      updateApiBaseUrl,
      loginWithCredentials,
      signOut,
      clearNotice,
    }),
    [
      session,
      isAuthenticating,
      sessionNotice,
      apiBaseUrl,
      apiClient,
      updateApiBaseUrl,
      loginWithCredentials,
      signOut,
      clearNotice,
    ],
  );

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
};

export function useAuth(): AuthContextValue {
  const ctx = useContext(AuthContext);
  if (!ctx) {
    throw new Error("useAuth must be used inside AuthProvider.");
  }
  return ctx;
}
