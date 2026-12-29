import React, { useEffect, useState } from "react";
import { Link, useLocation, useNavigate } from "react-router-dom";
import { Activity, KeyRound, Lock, LogOut, Settings } from "lucide-react";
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
    isVerifying,
    session,
    sessionNotice,
    verifyAndSignInWithToken,
    signOut,
    clearNotice,
  } = useAuth();
  const [tokenInput, setTokenInput] = useState("");
  const [formError, setFormError] = useState<string | null>(null);

  const [healthLoading, setHealthLoading] = useState(true);
  const [health, setHealth] = useState<HealthResponse | null>(null);
  const [healthError, setHealthError] = useState<string | null>(null);

  const navigate = useNavigate();
  const location = useLocation();
  const redirectTarget =
    (location.state as { from?: string } | null)?.from ?? "/";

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
    const result = await verifyAndSignInWithToken(tokenInput);
    if (!result.ok) {
      setFormError(result.error ?? "Authentication failed.");
      return;
    }
    setTokenInput("");
    navigate(redirectTarget, { replace: true });
  };

  return (
    <>
      <StatusBanner variant="warning" title="Interactive Password Login Endpoint Not Configured">
        The Spring Boot backend (`backend/rescue-api`) currently uses stateless JWT bearer
        authentication and does not expose a username/password login endpoint (`/api/v1/auth/login`).
        This dashboard will never simulate login or generate credentials client-side. To access
        protected emergency endpoints, supply a valid `VOLUNTEER` or `ADMIN` JWT issued by your
        authority environment.
      </StatusBanner>

      {sessionNotice ? (
        <StatusBanner variant="error" title="Session Notice">
          {sessionNotice}
        </StatusBanner>
      ) : null}

      <div className="auth-grid">
        <section className="panel" aria-labelledby="jwt-signin-heading">
          <div className="panel-header">
            <h2 id="jwt-signin-heading" className="panel-title">
              <KeyRound size={17} aria-hidden="true" style={{ verticalAlign: "text-bottom" }} />{" "}
              Operator Bearer JWT Session
            </h2>
            <Link to="/settings" className="btn">
              <Settings size={15} aria-hidden="true" />
              Configure API URL
            </Link>
          </div>

          {isAuthenticated && session ? (
            <div style={{ display: "flex", flexDirection: "column", gap: "1rem" }}>
              <StatusBanner variant="success" title="Operator Session Active">
                Bearer token verified against `GET /api/v1/emergencies`.
              </StatusBanner>
              <div className="detail-grid">
                <div className="kv-item">
                  <span className="kv-label">Subject (token claim)</span>
                  <span className="kv-value mono">{session.claims.subject ?? "—"}</span>
                </div>
                <div className="kv-item">
                  <span className="kv-label">Role (token claim)</span>
                  <span className="kv-value">{session.claims.role ?? "—"}</span>
                </div>
                <div className="kv-item">
                  <span className="kv-label">Token Expiry</span>
                  <span className="kv-value mono">
                    {session.claims.expiresAtMs
                      ? formatUtcTimestamp(new Date(session.claims.expiresAtMs).toISOString())
                      : "No exp claim"}
                  </span>
                </div>
                <div className="kv-item">
                  <span className="kv-label">Backend Verified At</span>
                  <span className="kv-value mono">{session.verifiedAtIso}</span>
                </div>
              </div>
              <div style={{ display: "flex", gap: "0.75rem", flexWrap: "wrap" }}>
                <Link to="/" className="btn btn-primary">
                  Open Operations Overview
                </Link>
                <button type="button" className="btn btn-danger" onClick={() => signOut()}>
                  <LogOut size={15} aria-hidden="true" />
                  Clear operator token
                </button>
              </div>
            </div>
          ) : (
            <form
              onSubmit={handleSubmit}
              style={{ display: "flex", flexDirection: "column", gap: "1rem" }}
            >
              <div className="field-group">
                <label htmlFor="bearer-token-input" className="field-label">
                  Signed Operator Bearer JWT (`VOLUNTEER` or `ADMIN`)
                </label>
                <textarea
                  id="bearer-token-input"
                  className="textarea"
                  placeholder="eyJhbGciOiJIUzI1NiJ9..."
                  value={tokenInput}
                  onChange={(e) => setTokenInput(e.target.value)}
                  disabled={isVerifying}
                  required
                />
                <span className="field-hint">
                  Stored only in browser `sessionStorage` and verified live against `GET
                  /api/v1/emergencies?page=0&size=1`.
                </span>
              </div>

              {formError ? <ErrorState title="Token verification failed" message={formError} /> : null}

              <div>
                <button type="submit" className="btn btn-primary" disabled={isVerifying}>
                  <Lock size={15} aria-hidden="true" />
                  {isVerifying ? "Verifying with backend..." : "Verify token & open dashboard"}
                </button>
              </div>
            </form>
          )}
        </section>

        <section className="panel" aria-labelledby="public-health-heading">
          <div className="panel-header">
            <h2 id="public-health-heading" className="panel-title">
              <Activity size={17} aria-hidden="true" style={{ verticalAlign: "text-bottom" }} />{" "}
              Public Gateway Health Check
            </h2>
          </div>

          {healthLoading ? (
            <LoadingState message="Probing GET /api/v1/health..." />
          ) : healthError ? (
            <ErrorState title="Backend health unreachable" message={healthError} />
          ) : health ? (
            <div className="detail-grid">
              <div className="kv-item">
                <span className="kv-label">Status</span>
                <span className="kv-value">{health.status}</span>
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
