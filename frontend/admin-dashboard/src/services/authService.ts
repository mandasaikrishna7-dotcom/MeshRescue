import type { AuthTokenResponse, UserProfileResponse, UserRole } from "../types/api";

const SESSION_STORAGE_KEY = "meshrescue.admin.session";

export interface OperatorSession {
  accessToken: string;
  userId: string | null;
  email: string;
  role: UserRole;
  expiresAtMs: number;
  verifiedAtIso: string;
}

export function isDashboardAuthorizedRole(role: UserRole): boolean {
  return role === "ADMIN" || role === "VOLUNTEER";
}

export function sessionFromAuthResponse(res: AuthTokenResponse): OperatorSession {
  const parsedExpiry = Date.parse(res.expiresAt);
  const fallbackExpiry = Date.now() + res.expiresInSeconds * 1000;
  return {
    accessToken: res.accessToken,
    userId: res.userId,
    email: res.email,
    role: res.role,
    expiresAtMs: Number.isNaN(parsedExpiry) ? fallbackExpiry : parsedExpiry,
    verifiedAtIso: new Date().toISOString(),
  };
}

export function applyVerifiedProfile(
  session: OperatorSession,
  profile: UserProfileResponse,
): OperatorSession {
  return {
    ...session,
    userId: profile.userId ?? session.userId,
    email: profile.email || session.email,
    role: profile.role,
    verifiedAtIso: new Date().toISOString(),
  };
}

export function isSessionExpired(session: OperatorSession, nowMs: number = Date.now()): boolean {
  return nowMs >= session.expiresAtMs;
}

export function loadStoredSession(nowMs: number = Date.now()): OperatorSession | null {
  try {
    const raw = window.sessionStorage.getItem(SESSION_STORAGE_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as Partial<OperatorSession>;
    if (
      typeof parsed.accessToken !== "string" ||
      parsed.accessToken.trim() === "" ||
      typeof parsed.email !== "string" ||
      typeof parsed.role !== "string" ||
      typeof parsed.expiresAtMs !== "number"
    ) {
      clearStoredSession();
      return null;
    }
    const session: OperatorSession = {
      accessToken: parsed.accessToken,
      userId: typeof parsed.userId === "string" ? parsed.userId : null,
      email: parsed.email,
      role: parsed.role as UserRole,
      expiresAtMs: parsed.expiresAtMs,
      verifiedAtIso: typeof parsed.verifiedAtIso === "string" ? parsed.verifiedAtIso : "",
    };
    if (isSessionExpired(session, nowMs) || !isDashboardAuthorizedRole(session.role)) {
      clearStoredSession();
      return null;
    }
    return session;
  } catch {
    clearStoredSession();
    return null;
  }
}

export function saveStoredSession(session: OperatorSession): void {
  try {
    window.sessionStorage.setItem(SESSION_STORAGE_KEY, JSON.stringify(session));
  } catch {
    // Ignore storage failures in restricted browser environments.
  }
}

export function clearStoredSession(): void {
  try {
    window.sessionStorage.removeItem(SESSION_STORAGE_KEY);
  } catch {
    // Ignore storage errors in restricted browser environments.
  }
}
