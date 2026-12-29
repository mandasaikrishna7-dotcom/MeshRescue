import React, { useEffect, useState } from "react";
import { Link, useLocation, useNavigate } from "react-router-dom";
import { Activity, Lock, LogOut, Settings, ShieldCheck } from "lucide-react";
import { formatUtcTimestamp } from "../components/common/Badges";
import { ErrorState, LoadingState, StatusBanner } from "../components/common/StateBanner";
import { useAuth } from "../context/AuthContext";
import { ApiClientError } from "../services/apiClient";
import type { HealthResponse } from "../types/api";

export const LoginPage: React.FC = () => {
  const {
    apiClient,
    apiBaseUrl,
    isAuthenticated,
    isAuthenticating,
    session,
    sessionNotice,
    loginWithCredentials,
    signOut,
    clearNotice,
  } = useAuth();
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [formError, setFormError] = useState<string | null>(null);

  const [healthLoading, setHealthLoading] = useState(true);
  const [health, setHealth] = useState<HealthResponse | null>(null);
  const [healthError, setHealthError] = useState<string | null>(null);

  const navigate = useNavigate();
  const location = useLocation();
  const redirectTarget = (location.state as { from?: string } | null)?.from ?? "/";

  useEffect(() => {
    const controller = new AbortController();
    setHealthLoading(true);
    setHealthError(null);
    apiClient
      .getHealth(controller.signal)
      .then((res) => {
        if (!controller.signal.aborted) {
          setHealth(res);
          setHealthLoading(false);
        }
      })
      .catch((err: unknown) => {
        if (err instanceof DOMException && err.name === "AbortError") {
          return;
        }
        setHealth(null);
        setHealthError(
          err instanceof ApiClientError ? err.message : "Backend health endpoint unreachable.",
        );
        setHealthLoading(false);
      });
    return () => controller.abort();
  }, [apiClient, apiBaseUrl]);

  const handleSubmit = async (event: React.FormEvent) => {
    event.preventDefault();
    setFormError(null);
    clearNotice();
    const result = await loginWithCredentials(email, password);
    if (!result.ok) {
      setFormError(result.error ?? "Authentication failed.");
      return;
    }
    setPassword("");
    navigate(redirectTarget, { replace: true });
  };

  return (
    <>
      {sessionNotice ? (
        <StatusBanner variant="error" title="Session Notice">
          {sessionNotice}
        </StatusBanner>
      ) : null}

      <div className="auth-grid">
        <section className="panel" aria-labelledby="operator-login-heading">
          <div className="panel-header">
            <h2 id="operator-login-heading" className="panel-title">
              <ShieldCheck
                size={17}
                aria-hidden="true"
                style={{ verticalAlign: "text-bottom" }}
              />{" "}
              Coordinator & Responder Sign In
            </h2>
            <Link to="/settings" className="btn">
              <Settings size={15} aria-hidden="true" />
              Configure API URL
            </Link>
          </div>

          {isAuthenticated && session ? (
            <div style={{ display: "flex", flexDirection: "column", gap: "1rem" }}>
              <StatusBanner variant="success" title="Authenticated Backend Session Active">
                Signed in via `POST /api/v1/auth/login`.
              </StatusBanner>
              <div className="detail-grid">
                <div className="kv-item">
                  <span className="kv-label">Email</span>
                  <span className="kv-value mono">{session.email}</span>
                </div>
                <div className="kv-item">
                  <span className="kv-label">Role</span>
                  <span className="kv-value">{session.role}</span>
                </div>
                <div className="kv-item">
                  <span className="kv-label">Token Expiry</span>
                  <span className="kv-value mono">
                    {formatUtcTimestamp(new Date(session.expiresAtMs).toISOString())}
                  </span>
                </div>
                <div className="kv-item">
                  <span className="kv-label">Verified At</span>
                  <span className="kv-value mono">{formatUtcTimestamp(session.verifiedAtIso)}</span>
                </div>
              </div>
              <div style={{ display: "flex", gap: "0.75rem", flexWrap: "wrap" }}>
                <Link to="/" className="btn btn-primary">
                  Open Operations Overview
                </Link>
                <button type="button" className="btn btn-danger" onClick={() => signOut()}>
                  <LogOut size={15} aria-hidden="true" />
                  Sign out
                </button>
              </div>
            </div>
          ) : (
            <form
              onSubmit={handleSubmit}
              style={{ display: "flex", flexDirection: "column", gap: "1rem" }}
            >
              <div className="field-group">
                <label htmlFor="login-email-input" className="field-label">
                  Operator Email
                </label>
                <input
                  id="login-email-input"
                  type="email"
                  autoComplete="username"
                  className="input"
                  placeholder="coordinator@meshrescue.org"
                  value={email}
                  onChange={(e) => setEmail(e.target.value)}
                  disabled={isAuthenticating}
                  required
                />
              </div>

              <div className="field-group">
                <label htmlFor="login-password-input" className="field-label">
                  Password
                </label>
                <input
                  id="login-password-input"
                  type="password"
                  autoComplete="current-password"
                  className="input"
                  value={password}
                  onChange={(e) => setPassword(e.target.value)}
                  disabled={isAuthenticating}
                  required
                />
                <span className="field-hint">
                  Authenticates against `POST /api/v1/auth/login`. Requires `VOLUNTEER` or `ADMIN`
                  role.
                </span>
              </div>

              {formError ? <ErrorState title="Sign in failed" message={formError} /> : null}

              <div>
                <button type="submit" className="btn btn-primary" disabled={isAuthenticating}>
                  <Lock size={15} aria-hidden="true" />
                  {isAuthenticating ? "Signing in..." : "Sign in"}
                </button>
              </div>
            </form>
          )}
        </section>

        <section className="panel" aria-labelledby="public-health-heading">
          <div className="panel-header">
            <h2 id="public-health-heading" className="panel-title">
              <Activity size={17} aria-hidden="true" style={{ verticalAlign: "text-bottom" }} />{" "}
              Backend Gateway Status
            </h2>
          </div>

          {healthLoading ? (
            <LoadingState message="Probing GET /api/v1/health..." />
          ) : healthError ? (
            <ErrorState title="Backend health unreachable" message={healthError} />
          ) : health ? (
            <div className="detail-grid">
              <div className="kv-item">
                <span className="kv-label">API Status</span>
                <span className="kv-value">{health.status}</span>
              </div>
              <div className="kv-item">
                <span className="kv-label">Database</span>
                <span className="kv-value">{health.database ?? "—"}</span>
              </div>
              <div className="kv-item">
                <span className="kv-label">Service</span>
                <span className="kv-value mono">{health.service}</span>
              </div>
              <div className="kv-item">
                <span className="kv-label">Offline-First Primary</span>
                <span className="kv-value">{String(health.offlineFirstPrimary)}</span>
              </div>
              <div className="kv-item">
                <span className="kv-label">Timestamp</span>
                <span className="kv-value mono">{formatUtcTimestamp(health.timestamp)}</span>
              </div>
            </div>
          ) : null}
        </section>
      </div>
    </>
  );
};
