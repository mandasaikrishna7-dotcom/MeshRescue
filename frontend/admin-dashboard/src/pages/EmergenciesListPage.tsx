import React, { useCallback, useEffect, useState } from "react";
import { Link } from "react-router-dom";
import { RefreshCw, RotateCcw } from "lucide-react";
import {
  AssignmentStatusBadge,
  EmergencyStatusBadge,
  ResponderTrustBadge,
  SeverityBadge,
  formatUtcTimestamp,
} from "../components/common/Badges";
import { Pagination } from "../components/common/Pagination";
import { EmptyState, ErrorState, LoadingState } from "../components/common/StateBanner";
import { useAuth } from "../context/AuthContext";
import { ApiClientError } from "../services/apiClient";
import type {
  EmergencyCategory,
  EmergencySeverity,
  EmergencyStatus,
  PagedEmergencyResponse,
} from "../types/api";

const SEVERITIES: EmergencySeverity[] = ["CRITICAL", "HIGH", "MODERATE"];
const CATEGORIES: EmergencyCategory[] = ["MEDICAL", "RESCUE", "HAZARD", "SUPPLIES", "OTHER"];
const STATUSES: EmergencyStatus[] = [
  "SAVED_LOCALLY",
  "ACKNOWLEDGED",
  "IN_PROGRESS",
  "RESOLVED",
  "CANCELLED",
];

export const EmergenciesListPage: React.FC = () => {
  const { apiClient } = useAuth();
  const [severity, setSeverity] = useState<EmergencySeverity | "">("");
  const [category, setCategory] = useState<EmergencyCategory | "">("");
  const [status, setStatus] = useState<EmergencyStatus | "">("");
  const [page, setPage] = useState(0);
  const [size, setSize] = useState(20);
  const [refreshTick, setRefreshTick] = useState(0);

  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [data, setData] = useState<PagedEmergencyResponse | null>(null);

  const triggerReload = useCallback(() => setRefreshTick((t) => t + 1), []);

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    setError(null);

    apiClient
      .listEmergencies(
        {
          severity: severity || undefined,
          category: category || undefined,
          status: status || undefined,
          page,
          size,
        },
        controller.signal,
      )
      .then((res) => {
        if (!controller.signal.aborted) {
          setData(res);
          setLoading(false);
        }
      })
      .catch((err: unknown) => {
        if (err instanceof DOMException && err.name === "AbortError") {
          return;
        }
        setData(null);
        setError(
          err instanceof ApiClientError
            ? err.message
            : "Failed to load emergencies from the backend.",
        );
        setLoading(false);
      });

    return () => controller.abort();
  }, [apiClient, severity, category, status, page, size, refreshTick]);

  const resetFilters = () => {
    setSeverity("");
    setCategory("");
    setStatus("");
    setPage(0);
  };

  return (
    <>
      <section className="panel" aria-label="Emergency filters">
        <div className="panel-header">
          <h2 className="panel-title">Emergency Request Filters</h2>
          <div style={{ display: "flex", gap: "0.5rem" }}>
            <button type="button" className="btn" onClick={resetFilters}>
              <RotateCcw size={15} aria-hidden="true" />
              Reset filters
            </button>
            <button type="button" className="btn btn-primary" onClick={triggerReload}>
              <RefreshCw size={15} aria-hidden="true" />
              Refresh
            </button>
          </div>
        </div>

        <div className="filter-bar">
          <div className="field-group">
            <label htmlFor="filter-severity" className="field-label">
              Severity
            </label>
            <select
              id="filter-severity"
              className="select"
              value={severity}
              onChange={(e) => {
                setSeverity(e.target.value as EmergencySeverity | "");
                setPage(0);
              }}
            >
              <option value="">All severities</option>
              {SEVERITIES.map((item) => (
                <option key={item} value={item}>
                  {item}
                </option>
              ))}
            </select>
          </div>

          <div className="field-group">
            <label htmlFor="filter-category" className="field-label">
              Category
            </label>
            <select
              id="filter-category"
              className="select"
              value={category}
              onChange={(e) => {
                setCategory(e.target.value as EmergencyCategory | "");
                setPage(0);
              }}
            >
              <option value="">All categories</option>
              {CATEGORIES.map((item) => (
                <option key={item} value={item}>
                  {item}
                </option>
              ))}
            </select>
          </div>

          <div className="field-group">
            <label htmlFor="filter-status" className="field-label">
              Emergency Status
            </label>
            <select
              id="filter-status"
              className="select"
              value={status}
              onChange={(e) => {
                setStatus(e.target.value as EmergencyStatus | "");
                setPage(0);
              }}
            >
              <option value="">All statuses</option>
              {STATUSES.map((item) => (
                <option key={item} value={item}>
                  {item}
                </option>
              ))}
            </select>
          </div>

          <div className="field-group">
            <label htmlFor="filter-size" className="field-label">
              Page size
            </label>
            <select
              id="filter-size"
              className="select"
              value={size}
              onChange={(e) => {
                setSize(Number(e.target.value));
                setPage(0);
              }}
            >
              <option value={10}>10</option>
              <option value={20}>20</option>
              <option value={50}>50</option>
              <option value={100}>100</option>
            </select>
          </div>
        </div>
      </section>

      <section className="panel" aria-labelledby="emergencies-table-heading">
        <div className="panel-header">
          <h2 id="emergencies-table-heading" className="panel-title">
            Synchronized Emergency Records
          </h2>
          {data ? (
            <span className="field-hint">{data.totalElements} matching records</span>
          ) : null}
        </div>

        {loading ? (
          <LoadingState message="Fetching paginated emergencies from GET /api/v1/emergencies..." />
        ) : error ? (
          <ErrorState message={error} onRetry={triggerReload} />
        ) : !data || data.content.length === 0 ? (
          <EmptyState
            title="No matching emergency records"
            description="Adjust filters or wait for citizen devices to synchronize new requests with the gateway."
          />
        ) : (
          <>
            <div className="table-wrapper">
              <table className="data-table">
                <thead>
                  <tr>
                    <th>ID</th>
                    <th>Severity</th>
                    <th>Category</th>
                    <th>Location Note</th>
                    <th>People</th>
                    <th>Status</th>
                    <th>Assignment</th>
                    <th>Trust</th>
                    <th>Created</th>
                    <th>Details</th>
                  </tr>
                </thead>
                <tbody>
                  {data.content.map((record) => (
                    <tr key={record.id}>
                      <td className="mono">{record.id}</td>
                      <td>
                        <SeverityBadge severity={record.severity} />
                      </td>
                      <td>{record.category}</td>
                      <td>
                        <div>{record.locationNote || "—"}</div>
                        {record.latitude !== null && record.longitude !== null ? (
                          <div className="field-hint mono">
                            {record.latitude.toFixed(5)}, {record.longitude.toFixed(5)}
                          </div>
                        ) : null}
                      </td>
                      <td>{record.affectedPeople}</td>
                      <td>
                        <EmergencyStatusBadge status={record.emergencyStatus} />
                      </td>
                      <td>
                        {record.activeAssignment ? (
                          <div style={{ display: "flex", flexDirection: "column", gap: "0.25rem" }}>
                            <AssignmentStatusBadge status={record.activeAssignment.assignmentStatus} />
                            <span className="field-hint mono">
                              {record.activeAssignment.volunteerEmail ?? "Volunteer"}
                            </span>
                          </div>
                        ) : (
                          <span className="badge badge-muted">Unassigned</span>
                        )}
                      </td>
                      <td>
                        <ResponderTrustBadge verified={record.responderVerified} />
                      </td>
                      <td className="mono">{formatUtcTimestamp(record.createdAt)}</td>
                      <td>
                        <Link to={`/emergencies/${record.id}`} className="btn">
                          View
                        </Link>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>

            <Pagination
              page={data.page}
              totalPages={data.totalPages}
              totalElements={data.totalElements}
              onPageChange={setPage}
              disabled={loading}
            />
          </>
        )}
      </section>
    </>
  );
};
