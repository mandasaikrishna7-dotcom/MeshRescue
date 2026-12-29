import type { UserRole } from "../types/api";

const SESSION_TOKEN_KEY = "meshrescue.admin.bearerToken";

export interface OperatorTokenClaims {
  subject: string | null;
  role: UserRole | string | null;
  issuer: string | null;
  expiresAtMs: number | null;
  expiredByClientClock: boolean;
}

export interface OperatorSession {
  bearerToken: string;
  claims: OperatorTokenClaims;
  verifiedAtIso: string;
}

function decodeBase64UrlJson(segment: string): Record<string, unknown> | null {
  try {
    const normalized = segment.replace(/-/g, "+").replace(/_/g, "/");
    const padLength = (4 - (normalized.length % 4)) % 4;
    const padded = normalized + "=".repeat(padLength);
    const decoded = window.atob(padded);
    const parsed: unknown = JSON.parse(decoded);
    return typeof parsed === "object" && parsed !== null && !Array.isArray(parsed)
      ? (parsed as Record<string, unknown>)
      : null;
  } catch {
    return null;
  }
}

/**
 * Inspects standard JWT structure and unverified payload claims for UI display only.
 * Cryptographic verification always happens on the Spring Boot backend (`JwtTokenService`).
 */
export function inspectJwtToken(rawToken: string, nowMs: number = Date.now()): {
  validFormat: boolean;
  claims: OperatorTokenClaims | null;
  error?: string;
} {
  const token = rawToken.trim();
  if (!token) {
    return { validFormat: false, claims: null, error: "Bearer token is required." };
  }

  const parts = token.split(".");
  if (parts.length !== 3 || parts.some((p) => p.trim() === "")) {
    return {
      validFormat: false,
      claims: null,
      error: "Token must be a three-segment JWT (header.payload.signature).",
    };
  }

  const payload = decodeBase64UrlJson(parts[1]);
  if (!payload) {
    return {
      validFormat: false,
      claims: null,
      error: "Token payload is not valid base64url-encoded JSON.",
    };
  }

  const expSeconds = typeof payload.exp === "number" ? payload.exp : null;
  const expiresAtMs = expSeconds !== null ? expSeconds * 1000 : null;
  const expiredByClientClock = expiresAtMs !== null && nowMs >= expiresAtMs;

  return {
    validFormat: true,
    claims: {
      subject: typeof payload.sub === "string" ? payload.sub : null,
      role: typeof payload.role === "string" ? payload.role : null,
      issuer: typeof payload.iss === "string" ? payload.iss : null,
      expiresAtMs,
      expiredByClientClock,
    },
  };
}

export function loadStoredSessionToken(): string | null {
  try {
    const raw = window.sessionStorage.getItem(SESSION_TOKEN_KEY);
    return raw && raw.trim() !== "" ? raw.trim() : null;
  } catch {
    return null;
  }
}

export function saveStoredSessionToken(token: string): void {
  try {
    window.sessionStorage.setItem(SESSION_TOKEN_KEY, token.trim());
  } catch {
    // Ignore storage errors in sandboxed contexts.
  }
}

export function clearStoredSessionToken(): void {
  try {
    window.sessionStorage.removeItem(SESSION_TOKEN_KEY);
  } catch {
    // Ignore storage errors in sandboxed contexts.
  }
}
