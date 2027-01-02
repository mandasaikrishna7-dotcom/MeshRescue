import React from "react";
import type { AssignmentStatus, EmergencySeverity, EmergencyStatus, SyncStatus } from "../../types/api";

export function formatUtcTimestamp(iso: string | null | undefined): string {
  if (!iso) return "—";
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return iso;
  return date.toISOString().replace("T", " ").replace(/\.\d+Z$/, " UTC");
}

export const SeverityBadge: React.FC<{ severity: EmergencySeverity }> = ({ severity }) => {
  const variant =
    severity === "CRITICAL" ? "badge-red" : severity === "HIGH" ? "badge-amber" : "badge-teal";
  return <span className={`badge ${variant}`}>{severity}</span>;
};

export const EmergencyStatusBadge: React.FC<{ status: EmergencyStatus }> = ({ status }) => {
  const variant =
    status === "RESOLVED"
      ? "badge-teal"
      : status === "IN_PROGRESS" || status === "ACKNOWLEDGED"
        ? "badge-blue"
        : status === "CANCELLED"
          ? "badge-muted"
          : "badge-amber";
  return <span className={`badge ${variant}`}>{status}</span>;
};

export const AssignmentStatusBadge: React.FC<{ status: AssignmentStatus }> = ({ status }) => {
  const variant =
    status === "RESOLVED"
      ? "badge-teal"
      : status === "ACCEPTED" || status === "EN_ROUTE" || status === "ARRIVED"
        ? "badge-blue"
        : status === "REJECTED" || status === "CANCELLED"
          ? "badge-red"
          : "badge-amber";
  return <span className={`badge ${variant}`}>{status}</span>;
};

export const SyncStatusBadge: React.FC<{ status: SyncStatus }> = ({ status }) => {
  const variant = status === "SYNCED_TO_GATEWAY" ? "badge-teal" : "badge-red";
  return <span className={`badge ${variant}`}>{status}</span>;
};

export const ResponderTrustBadge: React.FC<{ verified: boolean }> = ({ verified }) => {
  return verified ? (
    <span className="badge badge-teal">Responder Verified</span>
  ) : (
    <span className="badge badge-amber">Gateway Receipt Only (Unverified)</span>
  );
};
