import React, { useCallback, useEffect, useState } from "react";
import { Activity, RefreshCw, RotateCcw, Save, Search } from "lucide-react";
import {
  EmergencyStatusBadge,
  ResponderTrustBadge,
  SyncStatusBadge,
  formatUtcTimestamp,
} from "../components/common/Badges";
import { ErrorState, LoadingState, StatusBanner } from "../components/common/StateBanner";
import { describeApiTarget } from "../config/runtimeConfig";
import { useAuth } from "../context/AuthContext";
import { ApiClientError } from "../services/apiClient";
import type { HealthResponse, SyncStatusResponse } from "../types/api";

export const SettingsPage: React.FC = () => {
  const { apiBaseUrl, apiClient, isAuthenticated, updateApiBaseUrl } = useAuth();
  const [urlInput, setUrlInput] = useState(apiBaseUrl);
  const [urlError, setUrlError] = useState<string | null>(null);
  const [urlSavedNotice, setUrlSavedNotice] = useState<string | null>(null);

  const [healthLoading, setHealthLoading] = useState(true);
  const [health, setHealth] = useState<HealthResponse | null>(null);
  const [healthError, setHealthError] = useState<string | null>(null);

  const [messageIdInput, setMessageIdInput] = useState("");
  const [syncLookupLoading, setSyncLookupLoading] = useState(false);
  const [syncLookupResult, setSyncLookupResult] = useState<SyncStatusResponse | null>(null);
  const [syncLookupError, setSyncLookupError] = useState<string | null>(null);

  const runHealthCheck = useCallback(async () => {
    setHealthLoading(true);
    setHealthError(null);
    try {
      const response = await apiClient.getHealth();
      setHealth(response);
    } catch (err: unknown) {
      setHealth(null);
      setHealthError(
        err instanceof ApiClientError ? err.message : "Failed to reach /api/v1/health.",
      );
    } finally {
      setHealthLoading(false);
    }
  }, [apiClient]);

  useEffect(() => {
    void runHealthCheck();
  }, [runHealthCheck, apiBaseUrl]);

  const handleSaveBaseUrl = (event: React.FormEvent) => {
    event.preventDefault();
    setUrlError(null);
    setUrlSavedNotice(null);
    const result = updateApiBaseUrl(urlInput);
    if (!result.valid) {
      setUrlError(result.error ?? "Invalid API URL.");
      return;
    }
    setUrlInput(result.normalized);
    setUrlSavedNotice(`Active backend target updated to: ${describeApiTarget(result.normalized)}`);
  };

  const handleResetBaseUrl = () => {
    setUrlError(null);
    updateApiBaseUrl("");
    setUrlInput("");
    setUrlSavedNotice("Reset to default /api proxy mode.");
  };

  const handleSyncLookup = async (event: React.FormEvent) => {
    event.preventDefault();
    const trimmed = messageIdInput.trim();
    if (!trimmed) {
      setSyncLookupError("Enter an origin message UUID to query.");
      return;
    }
    setSyncLookupLoading(true);
    setSyncLookupResult(null);
    setSyncLookupError(null);
    try {
      const result = await apiClient.getSyncStatus(trimmed);
      setSyncLookupResult(result);
    } catch (err: unknown) {
      setSyncLookupError(
        err instanceof ApiClientError ? err.message : "Sync status lookup failed.",
      );
    } finally {
      setSyncLookupLoading(false);
    }
  };

  return (
    <>
      <section className="panel" aria-labelledby="api-config-heading">
        <div className="panel-header">
          <h2 id="api-config-heading" className="panel-title">
            Backend API Configuration
          </h2>
          <span className="badge badge-blue">{describeApiTarget(apiBaseUrl)}</span>
        </div>

        <form
          onSubmit={handleSaveBaseUrl}
          style={{ display: "flex", flexDirection: "column", gap: "1rem" }}
        >
          <div className="field-group">
            <label htmlFor="api-base-url-input" className="field-label">
              Rescue API Base URL
            </label>
            <input
              id="api-base-url-input"
              type="text"
              className="input mono"
              placeholder="Leave blank for /api proxy, or enter http://localhost:8080"
              value={urlInput}
              onChange={(e) => setUrlInput(e.target.value)}
            />
            <span className="field-hint">
              Blank uses relative `/api/v1/...` paths (forwarded by Vite dev proxy to
              `http://localhost:8080`). Direct cross-origin URLs require CORS support on your
              gateway or reverse proxy.
            </span>
          </div>

          {urlError ? <ErrorState title="Invalid configuration" message={urlError} /> : null}
          {urlSavedNotice ? (
            <StatusBanner variant="success" title="Configuration saved">
              {urlSavedNotice}
            </StatusBanner>
          ) : null}

          <div style={{ display: "flex", gap: "0.75rem", flexWrap: "wrap" }}>
            <button type="submit" className="btn btn-primary">
              <Save size={15} aria-hidden="true" />
              Save API target
            </button>
            <button type="button" className="btn" onClick={handleResetBaseUrl}>
              <RotateCcw size={15} aria-hidden="true" />
              Use default /api proxy
            </button>
          </div>
        </form>
      </section>

      <section className="panel" aria-labelledby="health-diagnostics-heading">
        <div className="panel-header">
          <h2 id="health-diagnostics-heading" className="panel-title">
            <Activity size={17} aria-hidden="true" style={{ verticalAlign: "text-bottom" }} />{" "}
            Gateway Health Probe (`GET /api/v1/health`)
          </h2>
          <button type="button" className="btn" onClick={() => void runHealthCheck()}>
            <RefreshCw size={15} aria-hidden="true" />
            Test connection
          </button>
        </div>

        {healthLoading ? (
          <LoadingState message="Testing connection to GET /api/v1/health..." />
        ) : healthError ? (
          <ErrorState title="Health check failed" message={healthError} onRetry={runHealthCheck} />
        ) : health ? (
          <div className="detail-grid">
            <div className="kv-item">
              <span className="kv-label">Status</span>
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
              <span className="kv-label">Server Timestamp</span>
              <span className="kv-value mono">{formatUtcTimestamp(health.timestamp)}</span>
            </div>
          </div>
        ) : null}
      </section>

      <section className="panel" aria-labelledby="sync-probe-heading">
        <div className="panel-header">
          <h2 id="sync-probe-heading" className="panel-title">
            Message Sync Status Lookup (`GET /api/v1/sync/status/{'{messageId}'}`)
          </h2>
        </div>

        {!isAuthenticated ? (
          <StatusBanner variant="info" title="Authentication Required for Sync Status">
            Sign in on the Operator Auth page with a verified JWT before querying `/api/v1/sync/status`.
          </StatusBanner>
        ) : (
          <form
            onSubmit={handleSyncLookup}
            style={{ display: "flex", flexDirection: "column", gap: "1rem" }}
          >
            <div className="field-group">
              <label htmlFor="sync-message-id-input" className="field-label">
                Origin Message UUID
              </label>
              <div style={{ display: "flex", gap: "0.75rem", flexWrap: "wrap" }}>
                <input
                  id="sync-message-id-input"
                  type="text"
                  className="input mono"
                  style={{ flex: 1, minWidth: "240px" }}
                  placeholder="e.g. 550e8400-e29b-41d4-a716-446655440000"
                  value={messageIdInput}
                  onChange={(e) => setMessageIdInput(e.target.value)}
                />
                <button type="submit" className="btn btn-primary" disabled={syncLookupLoading}>
                  <Search size={15} aria-hidden="true" />
                  {syncLookupLoading ? "Checking..." : "Query sync status"}
                </button>
              </div>
            </div>

            {syncLookupError ? (
              <ErrorState title="Sync lookup failed" message={syncLookupError} />
            ) : null}

            {syncLookupResult ? (
              <div className="detail-grid">
                <div className="kv-item">
                  <span className="kv-label">Sync Status</span>
                  <span className="kv-value">
                    <SyncStatusBadge status={syncLookupResult.syncStatus} />
                  </span>
                </div>
                <div className="kv-item">
                  <span className="kv-label">Emergency Status</span>
                  <span className="kv-value">
                    <EmergencyStatusBadge status={syncLookupResult.emergencyStatus} />
                  </span>
                </div>
                <div className="kv-item">
                  <span className="kv-label">Trust</span>
                  <span className="kv-value">
                    <ResponderTrustBadge verified={syncLookupResult.responderVerified} />
                  </span>
                </div>
                <div className="kv-item">
                  <span className="kv-label">Emergency ID</span>
                  <span className="kv-value mono">{syncLookupResult.emergencyId}</span>
                </div>
                <div className="kv-item">
                  <span className="kv-label">Origin Device</span>
                  <span className="kv-value mono">{syncLookupResult.originDeviceId}</span>
                </div>
                <div className="kv-item">
                  <span className="kv-label">Processed At</span>
                  <span className="kv-value mono">
                    {formatUtcTimestamp(syncLookupResult.processedAt)}
                  </span>
                </div>
              </div>
            ) : null}
          </form>
        )}
      </section>
    </>
  );
};
