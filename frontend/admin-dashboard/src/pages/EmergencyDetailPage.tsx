import React, { useCallback, useEffect, useState } from "react";
import { Link, useParams } from "react-router-dom";
import { ArrowLeft, RefreshCw } from "lucide-react";
import {
  EmergencyStatusBadge,
  ResponderTrustBadge,
  SeverityBadge,
  SyncStatusBadge,
  formatUtcTimestamp,
} from "../components/common/Badges";
import { ErrorState, LoadingState, StatusBanner } from "../components/common/StateBanner";
import { useAuth } from "../context/AuthContext";
import { ApiClientError } from "../services/apiClient";
import type { EmergencyRecordResponse, SyncStatusResponse } from "../types/api";

export const EmergencyDetailPage: React.FC = () => {
  const { id } = useParams<{ id: string }>();
  const { apiClient } = useAuth();
  const [refreshTick, setRefreshTick] = useState(0);

  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [record, setRecord] = useState<EmergencyRecordResponse | null>(null);

  const [syncLoading, setSyncLoading] = useState(false);
  const [syncStatus, setSyncStatus] = useState<SyncStatusResponse | null>(null);
  const [syncError, setSyncError] = useState<string | null>(null);

  const triggerReload = useCallback(() => setRefreshTick((t) => t + 1), []);

  useEffect(() => {
    if (!id) {
      setError("Emergency ID is missing from route.");
      setLoading(false);
      return;
    }

    const controller = new AbortController();
    setLoading(true);
    setError(null);
    setRecord(null);
    setSyncStatus(null);
    setSyncError(null);

    apiClient
      .getEmergencyById(id, controller.signal)
      .then((emergency) => {
        if (controller.signal.aborted) return;
        setRecord(emergency);
        setLoading(false);

        setSyncLoading(true);
        return apiClient
          .getSyncStatus(emergency.originMessageId, controller.signal)
          .then((syncRes) => {
            if (!controller.signal.aborted) {
              setSyncStatus(syncRes);
              setSyncLoading(false);
            }
          })
          .catch((syncErr: unknown) => {
            if (syncErr instanceof DOMException && syncErr.name === "AbortError") {
              return;
            }
            setSyncError(
              syncErr instanceof ApiClientError
                ? syncErr.message
                : "Sync receipt lookup failed.",
            );
            setSyncLoading(false);
          });
      })
      .catch((err: unknown) => {
        if (err instanceof DOMException && err.name === "AbortError") {
          return;
        }
        setError(
          err instanceof ApiClientError ? err.message : "Failed to load emergency details.",
        );
        setLoading(false);
      });

    return () => controller.abort();
  }, [apiClient, id, refreshTick]);

  return (
    <>
      <div className="panel-header" style={{ marginBottom: 0 }}>
        <Link to="/emergencies" className="btn">
          <ArrowLeft size={15} aria-hidden="true" />
          Back to emergencies
        </Link>
        <button type="button" className="btn" onClick={triggerReload}>
          <RefreshCw size={15} aria-hidden="true" />
          Refresh record
        </button>
      </div>

      {loading ? (
        <LoadingState message={`Loading emergency ${id ?? ""} from GET /api/v1/emergencies/{id}...`} />
      ) : error ? (
        <ErrorState title="Unable to load emergency record" message={error} onRetry={triggerReload} />
      ) : record ? (
        <>
          {!record.responderVerified ? (
            <StatusBanner variant="warning" title="Unverified Responder Status">
              `responderVerified` is false. This entry confirms gateway storage only and does not
              represent cryptographically verified responder acceptance or dispatch.
            </StatusBanner>
          ) : null}

          <section className="panel" aria-labelledby="emergency-summary-heading">
            <div className="panel-header">
              <div>
                <h2 id="emergency-summary-heading" className="panel-title">
                  {record.category} Emergency
                </h2>
                <div className="field-hint mono">{record.id}</div>
              </div>
              <div style={{ display: "flex", gap: "0.5rem", flexWrap: "wrap" }}>
                <SeverityBadge severity={record.severity} />
                <EmergencyStatusBadge status={record.emergencyStatus} />
                <ResponderTrustBadge verified={record.responderVerified} />
              </div>
            </div>

            <div className="detail-grid">
              <div className="kv-item">
                <span className="kv-label">Affected People</span>
                <span className="kv-value">{record.affectedPeople}</span>
              </div>
              <div className="kv-item">
                <span className="kv-label">Location Note</span>
                <span className="kv-value">{record.locationNote || "—"}</span>
              </div>
              <div className="kv-item">
                <span className="kv-label">Coordinates</span>
                <span className="kv-value mono">
                  {record.latitude !== null && record.longitude !== null
                    ? `${record.latitude}, ${record.longitude}`
                    : "Not provided"}
                </span>
              </div>
              <div className="kv-item">
                <span className="kv-label">Origin Message ID</span>
                <span className="kv-value mono">{record.originMessageId}</span>
              </div>
              <div className="kv-item">
                <span className="kv-label">Origin Device ID</span>
                <span className="kv-value mono">{record.originDeviceId}</span>
              </div>
              <div className="kv-item">
                <span className="kv-label">Created At</span>
                <span className="kv-value mono">{formatUtcTimestamp(record.createdAt)}</span>
              </div>
              <div className="kv-item">
                <span className="kv-label">Updated At</span>
                <span className="kv-value mono">{formatUtcTimestamp(record.updatedAt)}</span>
              </div>
            </div>

            <div className="kv-item" style={{ marginTop: "1rem" }}>
              <span className="kv-label">Situation Details</span>
              <p className="kv-value" style={{ margin: "0.25rem 0 0", whiteSpace: "pre-wrap" }}>
                {record.details || "No additional details recorded."}
              </p>
            </div>
          </section>

          <section className="panel" aria-labelledby="sync-receipt-heading">
            <div className="panel-header">
              <h2 id="sync-receipt-heading" className="panel-title">
                Gateway Synchronization Telemetry (`GET /api/v1/sync/status/{record.originMessageId}`)
              </h2>
              {syncStatus ? <SyncStatusBadge status={syncStatus.syncStatus} /> : null}
            </div>

            {syncLoading ? (
              <LoadingState message="Checking gateway sync status..." />
            ) : syncError ? (
              <ErrorState title="Gateway sync lookup unavailable" message={syncError} />
            ) : syncStatus ? (
              <div className="detail-grid">
                <div className="kv-item">
                  <span className="kv-label">Sync Status</span>
                  <span className="kv-value">{syncStatus.syncStatus}</span>
                </div>
                <div className="kv-item">
                  <span className="kv-label">Linked Emergency ID</span>
                  <span className="kv-value mono">{syncStatus.emergencyId}</span>
                </div>
                <div className="kv-item">
                  <span className="kv-label">Gateway Received At</span>
                  <span className="kv-value mono">{formatUtcTimestamp(syncStatus.receivedAt)}</span>
                </div>
                <div className="kv-item">
                  <span className="kv-label">Gateway Processed At</span>
                  <span className="kv-value mono">{formatUtcTimestamp(syncStatus.processedAt)}</span>
                </div>
              </div>
            ) : null}
          </section>
        </>
      ) : null}
    </>
  );
};
