import React, { useCallback, useEffect, useState } from "react";
import { Link, useParams } from "react-router-dom";
import { ArrowLeft, RefreshCw, UserCheck } from "lucide-react";
import {
  AssignmentStatusBadge,
  EmergencyStatusBadge,
  ResponderTrustBadge,
  SeverityBadge,
  SyncStatusBadge,
  formatUtcTimestamp,
} from "../components/common/Badges";
import { ErrorState, LoadingState, StatusBanner } from "../components/common/StateBanner";
import { useAuth } from "../context/AuthContext";
import { ApiClientError } from "../services/apiClient";
import type {
  AssignmentResponse,
  EmergencyRecordResponse,
  SyncStatusResponse,
  VolunteerSummaryResponse,
} from "../types/api";

function isActiveAssignmentStatus(status: string | undefined | null): boolean {
  return (
    status === "ASSIGNED" ||
    status === "ACCEPTED" ||
    status === "EN_ROUTE" ||
    status === "ARRIVED"
  );
}

export const EmergencyDetailPage: React.FC = () => {
  const { id } = useParams<{ id: string }>();
  const { apiClient, session } = useAuth();
  const isAdmin = session?.role === "ADMIN";
  const [refreshTick, setRefreshTick] = useState(0);

  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [record, setRecord] = useState<EmergencyRecordResponse | null>(null);

  const [syncLoading, setSyncLoading] = useState(false);
  const [syncStatus, setSyncStatus] = useState<SyncStatusResponse | null>(null);
  const [syncError, setSyncError] = useState<string | null>(null);

  const [assignment, setAssignment] = useState<AssignmentResponse | null>(null);
  const [volunteers, setVolunteers] = useState<VolunteerSummaryResponse[]>([]);
  const [volunteersLoading, setVolunteersLoading] = useState(false);
  const [volunteersError, setVolunteersError] = useState<string | null>(null);

  const [selectedVolunteerId, setSelectedVolunteerId] = useState("");
  const [assignNotes, setAssignNotes] = useState("");
  const [assignSubmitting, setAssignSubmitting] = useState(false);
  const [assignError, setAssignError] = useState<string | null>(null);
  const [assignSuccess, setAssignSuccess] = useState<string | null>(null);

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
    setAssignment(null);

    apiClient
      .getEmergencyById(id, controller.signal)
      .then((emergency) => {
        if (controller.signal.aborted) return;
        setRecord(emergency);
        setLoading(false);

        setSyncLoading(true);
        const syncPromise = apiClient
          .getSyncStatus(emergency.originMessageId, controller.signal)
          .then((syncRes) => {
            if (!controller.signal.aborted) {
              setSyncStatus(syncRes);
              setSyncLoading(false);
            }
          })
          .catch((syncErr: unknown) => {
            if (syncErr instanceof DOMException && syncErr.name === "AbortError") return;
            setSyncError(
              syncErr instanceof ApiClientError
                ? syncErr.message
                : "Sync receipt lookup failed.",
            );
            setSyncLoading(false);
          });

        const assignPromise = apiClient
          .getEmergencyAssignment(id, controller.signal)
          .then((assignRes) => {
            if (!controller.signal.aborted) {
              setAssignment(assignRes);
            }
          })
          .catch((err: unknown) => {
            if (err instanceof DOMException && err.name === "AbortError") return;
          });

        return Promise.allSettled([syncPromise, assignPromise]);
      })
      .catch((err: unknown) => {
        if (err instanceof DOMException && err.name === "AbortError") return;
        setError(
          err instanceof ApiClientError ? err.message : "Failed to load emergency details.",
        );
        setLoading(false);
      });

    return () => controller.abort();
  }, [apiClient, id, refreshTick]);

  const canAssign =
    isAdmin &&
    record !== null &&
    record.emergencyStatus !== "RESOLVED" &&
    record.emergencyStatus !== "CANCELLED" &&
    !isActiveAssignmentStatus(assignment?.assignmentStatus ?? record.activeAssignment?.assignmentStatus);

  useEffect(() => {
    if (!canAssign) return;
    const controller = new AbortController();
    setVolunteersLoading(true);
    setVolunteersError(null);
    apiClient
      .listVolunteers(controller.signal)
      .then((list) => {
        if (controller.signal.aborted) return;
        const safeList = Array.isArray(list) ? list : [];
        setVolunteers(safeList);
        setVolunteersLoading(false);
        const firstAvailable = safeList.find((v) => v.available && v.enabled);
        setSelectedVolunteerId((cur) => {
          if (cur && safeList.some((v) => v.userId === cur && v.available && v.enabled)) return cur;
          return firstAvailable?.userId ?? "";
        });
      })
      .catch((err: unknown) => {
        if (err instanceof DOMException && err.name === "AbortError") return;
        setVolunteersError(
          err instanceof ApiClientError ? err.message : "Unable to load volunteers list.",
        );
        setVolunteersLoading(false);
      });
    return () => controller.abort();
  }, [apiClient, canAssign, refreshTick]);

  const handleAssignSubmit = async (event: React.FormEvent) => {
    event.preventDefault();
    if (!record) return;
    setAssignError(null);
    setAssignSuccess(null);

    const chosen = volunteers.find((v) => v.userId === selectedVolunteerId);
    if (!chosen) {
      setAssignError("Select an available volunteer before assigning.");
      return;
    }
    if (!chosen.available || !chosen.enabled) {
      setAssignError(`Volunteer ${chosen.email} is currently unavailable and cannot be assigned.`);
      return;
    }

    setAssignSubmitting(true);
    try {
      const created = await apiClient.assignVolunteer({
        emergencyId: record.id,
        volunteerUserId: chosen.userId,
        notes: assignNotes.trim() || undefined,
      });
      setAssignment(created);
      setAssignNotes("");
      setAssignSuccess(`Assigned ${created.volunteerEmail ?? chosen.email} (${created.assignmentStatus}).`);
      triggerReload();
    } catch (err: unknown) {
      setAssignError(
        err instanceof ApiClientError ? err.message : "Failed to assign volunteer.",
      );
    } finally {
      setAssignSubmitting(false);
    }
  };

  const activeVolunteerEmail =
    assignment?.volunteerEmail ??
    record?.activeAssignment?.volunteerEmail ??
    syncStatus?.assignedVolunteerEmail ??
    null;
  const currentAssignmentStatus =
    assignment?.assignmentStatus ??
    record?.activeAssignment?.assignmentStatus ??
    syncStatus?.assignmentStatus ??
    null;
  const historyItems = assignment?.history ?? syncStatus?.responseHistory ?? [];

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
              `responderVerified` is false. Gateway sync and server assignment records do not
              represent agency cryptographic verification unless verified by trusted authority keys.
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
                {currentAssignmentStatus ? (
                  <AssignmentStatusBadge status={currentAssignmentStatus} />
                ) : null}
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

          <section className="panel" aria-labelledby="assignment-section-heading">
            <div className="panel-header">
              <h2 id="assignment-section-heading" className="panel-title">
                <UserCheck size={17} aria-hidden="true" style={{ verticalAlign: "text-bottom" }} />{" "}
                Volunteer Assignment & Response Status
              </h2>
              {currentAssignmentStatus ? (
                <AssignmentStatusBadge status={currentAssignmentStatus} />
              ) : (
                <span className="badge badge-muted">UNASSIGNED</span>
              )}
            </div>

            {assignSuccess ? (
              <div style={{ marginBottom: "1rem" }}>
                <StatusBanner variant="success" title="Assignment Created">
                  {assignSuccess}
                </StatusBanner>
              </div>
            ) : null}

            {activeVolunteerEmail ? (
              <div className="detail-grid" style={{ marginBottom: "1rem" }}>
                <div className="kv-item">
                  <span className="kv-label">Assigned Volunteer</span>
                  <span className="kv-value mono">{activeVolunteerEmail}</span>
                </div>
                <div className="kv-item">
                  <span className="kv-label">Assignment Status</span>
                  <span className="kv-value">{currentAssignmentStatus ?? "—"}</span>
                </div>
                <div className="kv-item">
                  <span className="kv-label">Assigned At</span>
                  <span className="kv-value mono">
                    {formatUtcTimestamp(assignment?.assignedAt ?? record.activeAssignment?.assignedAt)}
                  </span>
                </div>
                <div className="kv-item">
                  <span className="kv-label">Last Response Update</span>
                  <span className="kv-value mono">
                    {formatUtcTimestamp(assignment?.updatedAt ?? record.activeAssignment?.updatedAt)}
                  </span>
                </div>
                {assignment?.notes ? (
                  <div className="kv-item">
                    <span className="kv-label">Dispatch Notes</span>
                    <span className="kv-value">{assignment.notes}</span>
                  </div>
                ) : null}
                {assignment?.rejectionReason ? (
                  <div className="kv-item">
                    <span className="kv-label">Rejection Reason</span>
                    <span className="kv-value">{assignment.rejectionReason}</span>
                  </div>
                ) : null}
              </div>
            ) : null}

            {canAssign ? (
              <form
                onSubmit={handleAssignSubmit}
                style={{ display: "flex", flexDirection: "column", gap: "1rem" }}
              >
                {volunteersLoading ? (
                  <LoadingState message="Loading volunteers from GET /api/v1/volunteers..." />
                ) : volunteersError ? (
                  <ErrorState title="Could not load volunteers" message={volunteersError} />
                ) : volunteers.length === 0 ? (
                  <StatusBanner variant="info" title="No Provisioned Volunteers">
                    Provision a VOLUNTEER account on the User Provisioning page first.
                  </StatusBanner>
                ) : (
                  <>
                    <div className="filter-bar">
                      <div className="field-group">
                        <label htmlFor="assign-volunteer-select" className="field-label">
                          Select Available Volunteer
                        </label>
                        <select
                          id="assign-volunteer-select"
                          className="select"
                          value={selectedVolunteerId}
                          onChange={(e) => {
                            setSelectedVolunteerId(e.target.value);
                            setAssignError(null);
                          }}
                          disabled={assignSubmitting}
                        >
                          <option value="">Choose an available volunteer...</option>
                          {volunteers.map((v) => (
                            <option
                              key={v.userId}
                              value={v.userId}
                              disabled={!v.available || !v.enabled}
                            >
                              {v.email} — {v.available && v.enabled ? "Available" : "Unavailable"}
                              {v.capabilities ? ` (${v.capabilities})` : ""}
                            </option>
                          ))}
                        </select>
                        <span className="field-hint">
                          Unavailable volunteers cannot be assigned to emergencies.
                        </span>
                      </div>

                      <div className="field-group">
                        <label htmlFor="assign-notes-input" className="field-label">
                          Dispatch Notes (optional)
                        </label>
                        <input
                          id="assign-notes-input"
                          type="text"
                          className="input"
                          placeholder="Instructions or staging point"
                          value={assignNotes}
                          onChange={(e) => setAssignNotes(e.target.value)}
                          disabled={assignSubmitting}
                        />
                      </div>
                    </div>

                    {assignError ? (
                      <ErrorState title="Assignment rejected" message={assignError} />
                    ) : null}

                    <div>
                      <button
                        type="submit"
                        className="btn btn-primary"
                        disabled={assignSubmitting || !selectedVolunteerId}
                      >
                        <UserCheck size={15} aria-hidden="true" />
                        {assignSubmitting ? "Assigning..." : "Assign available volunteer"}
                      </button>
                    </div>
                  </>
                )}
              </form>
            ) : !activeVolunteerEmail && !isAdmin ? (
              <StatusBanner variant="info" title="Administrator Assignment Required">
                No volunteer is currently assigned. Only ADMIN accounts can assign volunteers.
              </StatusBanner>
            ) : null}

            {historyItems.length > 0 ? (
              <div style={{ marginTop: "1rem" }}>
                <div className="kv-label" style={{ marginBottom: "0.5rem" }}>
                  Response History
                </div>
                <div className="table-wrapper">
                  <table className="data-table">
                    <thead>
                      <tr>
                        <th>Transition</th>
                        <th>Note</th>
                        <th>Occurred</th>
                      </tr>
                    </thead>
                    <tbody>
                      {historyItems.map((h) => (
                        <tr key={h.id}>
                          <td>
                            {h.fromStatus ? `${h.fromStatus} -> ` : ""}
                            <AssignmentStatusBadge status={h.toStatus} />
                          </td>
                          <td>{h.note || "—"}</td>
                          <td className="mono">{formatUtcTimestamp(h.occurredAt)}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              </div>
            ) : null}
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
