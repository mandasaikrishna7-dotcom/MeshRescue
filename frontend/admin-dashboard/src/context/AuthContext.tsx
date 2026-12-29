import React, { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState } from "react";
import { getStoredApiBaseUrl, setStoredApiBaseUrl } from "../config/runtimeConfig";
import { ApiClientError, RescueApiClient } from "../services/apiClient";
import {
  clearStoredSessionToken,
  inspectJwtToken,
  loadStoredSessionToken,
  saveStoredSessionToken,
  type OperatorSession,
} from "../services/authService";

export interface AuthVerificationResult {
  ok: boolean;
  error?: string;
}

export interface AuthContextValue {
  session: OperatorSession | null;
  isAuthenticated: boolean;
  isVerifying: boolean;
  sessionNotice: string | null;
  apiBaseUrl: string;
  apiClient: RescueApiClient;
  updateApiBaseUrl: (raw: string) => { valid: boolean; normalized: string; error?: string };
  verifyAndSignInWithToken: (rawToken: string) => Promise<AuthVerificationResult>;
  signOut: (notice?: string) => void;
  clearNotice: () => void;
}

const AuthContext = createContext<AuthContextValue | null>(null);

export const AuthProvider: React.FC<{
  children: React.ReactNode;
  initialFetchImpl?: typeof fetch;
}> = ({ children, initialFetchImpl }) => {
  const [apiBaseUrl, setApiBaseUrl] = useState<string>(() => getStoredApiBaseUrl());
  const [session, setSession] = useState<OperatorSession | null>(() => {
    const existing = loadStoredSessionToken();
    if (!existing) return null;
    const inspected = inspectJwtToken(existing);
    if (!inspected.validFormat || !inspected.claims || inspected.claims.expiredByClientClock) {
      clearStoredSessionToken();
      return null;
    }
    return {
      bearerToken: existing,
      claims: inspected.claims,
      verifiedAtIso: "Restored session (awaiting backend request)",
    };
  });
  const [isVerifying, setIsVerifying] = useState(false);
  const [sessionNotice, setSessionNotice] = useState<string | null>(null);

  const tokenRef = useRef<string | null>(session?.bearerToken ?? null);
  tokenRef.current = session?.bearerToken ?? null;

  const baseUrlRef = useRef<string>(apiBaseUrl);
  baseUrlRef.current = apiBaseUrl;

  const signOut = useCallback((notice?: string) => {
    clearStoredSessionToken();
    tokenRef.current = null;
    setSession(null);
    setSessionNotice(notice ?? null);
  }, []);

  const handleUnauthorized = useCallback(() => {
    if (tokenRef.current) {
      signOut("Your backend bearer token expired or was rejected (401). Sign in again.");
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

  // Validate a restored session against the backend on mount if one exists in sessionStorage.
  useEffect(() => {
    const restoredToken = tokenRef.current;
    if (!restoredToken) return;
    const controller = new AbortController();
    apiClient
      .listEmergencies({ page: 0, size: 1 }, controller.signal, restoredToken)
      .then(() => {
        setSession((prev) =>
          prev && prev.bearerToken === restoredToken
            ? { ...prev, verifiedAtIso: new Date().toISOString() }
            : prev,
        );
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
  }, [apiClient, signOut]);

  const updateApiBaseUrl = useCallback((raw: string) => {
    const result = setStoredApiBaseUrl(raw);
    if (result.valid) {
      baseUrlRef.current = result.normalized;
      setApiBaseUrl(result.normalized);
    }
    return result;
  }, []);

  const verifyAndSignInWithToken = useCallback(
    async (rawToken: string): Promise<AuthVerificationResult> => {
      const inspected = inspectJwtToken(rawToken);
      if (!inspected.validFormat || !inspected.claims) {
        return { ok: false, error: inspected.error ?? "Invalid JWT format." };
      }
      if (inspected.claims.expiredByClientClock) {
        return { ok: false, error: "This JWT has already expired according to its exp claim." };
      }

      const trimmedToken = rawToken.trim();
      setIsVerifying(true);
      setSessionNotice(null);
      try {
        await apiClient.listEmergencies({ page: 0, size: 1 }, undefined, trimmedToken);
        saveStoredSessionToken(trimmedToken);
        tokenRef.current = trimmedToken;
        setSession({
          bearerToken: trimmedToken,
          claims: inspected.claims,
          verifiedAtIso: new Date().toISOString(),
        });
        return { ok: true };
      } catch (error: unknown) {
        const message =
          error instanceof ApiClientError
            ? error.message
            : "Failed to verify operator token with the MeshRescue backend.";
        return { ok: false, error: message };
      } finally {
        setIsVerifying(false);
      }
    },
    [apiClient],
  );

  const clearNotice = useCallback(() => setSessionNotice(null), []);

  const value = useMemo<AuthContextValue>(
    () => ({
      session,
      isAuthenticated: session !== null,
      isVerifying,
      sessionNotice,
      apiBaseUrl,
      apiClient,
      updateApiBaseUrl,
      verifyAndSignInWithToken,
      signOut,
      clearNotice,
    }),
    [
      session,
      isVerifying,
      sessionNotice,
      apiBaseUrl,
      apiClient,
      updateApiBaseUrl,
      verifyAndSignInWithToken,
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
