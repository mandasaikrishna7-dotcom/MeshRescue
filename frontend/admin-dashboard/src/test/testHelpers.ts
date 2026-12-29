import type { OperatorSession } from "../services/authService";
import type { UserRole } from "../types/api";

export function seedOperatorSession(
  role: UserRole = "ADMIN",
  overrides: Partial<OperatorSession> = {},
): OperatorSession {
  const session: OperatorSession = {
    accessToken: "jwt-access-token-test",
    userId: "11111111-1111-4111-8111-111111111111",
    email: `${role.toLowerCase()}@meshrescue.org`,
    role,
    expiresAtMs: Date.now() + 3600_000,
    verifiedAtIso: "2026-12-29T18:00:00Z",
    ...overrides,
  };
  window.sessionStorage.setItem("meshrescue.admin.session", JSON.stringify(session));
  return session;
}
