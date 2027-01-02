import React, { useCallback, useEffect, useState } from "react";
import { Link } from "react-router-dom";
import {
  Activity,
  AlertOctagon,
  AlertTriangle,
  CheckCircle2,
  Clock,
  RefreshCw,
} from "lucide-react";
import {
  AssignmentStatusBadge,
  EmergencyStatusBadge,
  ResponderTrustBadge,
  SeverityBadge,
  formatUtcTimestamp,
} from "../components/common/Badges";
import { MetricCard } from "../components/common/MetricCard";
import { EmptyState, ErrorState, LoadingState, StatusBanner } from "../components/common/StateBanner";
import { useAuth } from "../context/AuthContext";
import { ApiClientError } from "../services/apiClient";
import type { EmergencyRecordResponse, HealthResponse } from "../types/api";

interface MetricSlice {
  loading: boolean;
  value: number | null;
  error: string | null;
}

interface OverviewState {
  health: {
    loading: boolean;
    data: HealthResponse | null;
    error: string | null;
  };
  totalMetric: MetricSlice;
  criticalMetric: MetricSlice;
  inProgressMetric: MetricSlice;
  resolvedMetric: MetricSlice;
  recentLoading: boolean;
  recentRecords: EmergencyRecordResponse[];
  recentError: string | null;
}

const INITIAL_METRIC: MetricSlice = { loading: true, value: null, error: null };

function describeError(error: unknown): string {
  if (error instanceof ApiClientError) return error.message;
  if (error instanceof Error) return error.message;
  return "Request failed.";
}

export const DashboardOverviewPage: React.FC = () => {
  const { apiClient } = useAuth();
  const [refreshTick, setRefreshTick] = useState(0);
  const [state, setState] = useState<OverviewState>({
    health: { loading: true, data: null, error: null },
    totalMetric: INITIAL_METRIC,
    criticalMetric: INITIAL_METRIC,
    inProgressMetric: INITIAL_METRIC,
    resolvedMetric: INITIAL_METRIC,
    recentLoading: true,
    recentRecords: [],
    recentError: null,
  });

  const refresh = useCallback(() => setRefreshTick((t) => t + 1), []);

  useEffect(() => {
    const controller = new AbortController();
    setState({
      health: { loading: true, data: null, error: null },
      totalMetric: INITIAL_METRIC,
      criticalMetric: INITIAL_METRIC,
      inProgressMetric: INITIAL_METRIC,
      resolvedMetric: INITIAL_METRIC,
      recentLoading: true,
      recentRecords: [],
      recentError: null,
    });

    const loadOverview = async () => {
      const [healthRes, recentRes, criticalRes, inProgressRes, resolvedRes] =
        await Promise.allSettled([
          apiClient.getHealth(controller.signal),
          apiClient.listEmergencies({ page: 0, size: 10 }, controller.signal),
          apiClient.listEmergencies({ severity: "CRITICAL", page: 0, size: 1 }, controller.signal),
          apiClient.listEmergencies({ status: "IN_PROGRESS", page: 0, size: 1 }, controller.signal),
          apiClient.listEmergencies({ status: "RESOLVED", page: 0, size: 1 }, controller.signal),
        ]);

      if (controller.signal.aborted) return;

      const toMetric = (result: PromiseSettledResult<{ totalElements: number }>): MetricSlice =>
        result.status === "fulfilled"
          ? { loading: false, value: result.value.totalElements, error: null }
          : { loading: false, value: null, error: describeError(result.reason) };

      setState({
        health:
          healthRes.status === "fulfilled"
            ? { loading: false, data: healthRes.value, error: null }
            : { loading: false, data: null, error: describeError(healthRes.reason) },
        totalMetric: toMetric(recentRes),
        criticalMetric: toMetric(criticalRes),
        inProgressMetric: toMetric(inProgressRes),
        resolvedMetric: toMetric(resolvedRes),
        recentLoading: false,
        recentRecords: recentRes.status === "fulfilled" ? recentRes.value.content : [],
        recentError: recentRes.status === "rejected" ? describeError(recentRes.reason) : null,
      });
    };

    void loadOverview();
    return () => controller.abort();
  }, [apiClient, refreshTick]);

  return (
    <>
      <div className="panel-header" style={{ marginBottom: 0 }}>
        <div>
          <h2 style={{ margin: 0, fontSize: "1.2rem" }}>Backend Operations Overview</h2>
          <p className="field-hint" style={{ margin: "0.25rem 0 0" }}>
            Live metrics aggregated strictly from `GET /api/v1/health` and `GET
            /api/v1/emergencies`.
          </p>
        </div>
        <button type="button" className="btn" onClick={refresh}>
          <RefreshCw size={15} aria-hidden="true" />
          Refresh metrics
        </button>
      </div>

      <StatusBanner variant="info" title="Offline-First Verification Model">
        Records listed here reached the rescue gateway via citizen or relay sync. A server record
        never replaces cryptographic responder verification (`responderVerified`).
      </StatusBanner>

      <div className="metrics-grid">
        <MetricCard
          label="Gateway Health"
          value={state.health.data ? state.health.data.status : null}
          subtext={
            state.health.data
              ? `${state.health.data.service}${state.health.data.database ? ` · DB ${state.health.data.database}` : ""} · ${formatUtcTimestamp(state.health.data.timestamp)}`
              : undefined
          }
          loading={state.health.loading}
          unavailableReason={state.health.error}
          accent="teal"
          icon={<Activity size={16} aria-hidden="true" />}
        />

        <MetricCard
          label="Total Synced Emergencies"
          value={state.totalMetric.value}
          subtext="Returned by PagedEmergencyResponse.totalElements"
          loading={state.totalMetric.loading}
          unavailableReason={state.totalMetric.error}
          accent="blue"
          icon={<AlertOctagon size={16} aria-hidden="true" />}
        />

        <MetricCard
          label="Critical Severity"
          value={state.criticalMetric.value}
          subtext="Filtered by severity=CRITICAL"
          loading={state.criticalMetric.loading}
          unavailableReason={state.criticalMetric.error}
          accent="critical"
          icon={<AlertTriangle size={16} aria-hidden="true" />}
        />

        <MetricCard
          label="In Progress"
          value={state.inProgressMetric.value}
          subtext="Filtered by status=IN_PROGRESS"
          loading={state.inProgressMetric.loading}
          unavailableReason={state.inProgressMetric.error}
          accent="amber"
          icon={<Clock size={16} aria-hidden="true" />}
        />

        <MetricCard
          label="Resolved"
          value={state.resolvedMetric.value}
          subtext="Filtered by status=RESOLVED"
          loading={state.resolvedMetric.loading}
          unavailableReason={state.resolvedMetric.error}
          accent="teal"
          icon={<CheckCircle2 size={16} aria-hidden="true" />}
        />
      </div>

      <section className="panel" aria-labelledby="recent-emergencies-heading">
        <div className="panel-header">
          <h2 id="recent-emergencies-heading" className="panel-title">
            Recently Synced Emergencies
          </h2>
          <Link to="/emergencies" className="btn">
            View all requests
          </Link>
        </div>

        {state.recentLoading ? (
          <LoadingState message="Loading latest synced emergency records..." />
        ) : state.recentError ? (
          <ErrorState message={state.recentError} onRetry={refresh} />
        ) : state.recentRecords.length === 0 ? (
          <EmptyState
            title="No emergency records synced to backend"
            description="The backend returned 0 emergency records. Offline citizen SOS alerts may still reside on local mesh devices until internet connectivity reaches a gateway."
          />
        ) : (
          <div className="table-wrapper">
            <table className="data-table">
              <thead>
                <tr>
                  <th>Severity</th>
                  <th>Category</th>
                  <th>Location</th>
                  <th>People</th>
                  <th>Status</th>
                  <th>Assignment</th>
                  <th>Trust</th>
                  <th>Updated</th>
                  <th>Action</th>
                </tr>
              </thead>
              <tbody>
                {state.recentRecords.map((item) => (
                  <tr key={item.id}>
                    <td>
                      <SeverityBadge severity={item.severity} />
                    </td>
                    <td>{item.category}</td>
                    <td>{item.locationNote || "—"}</td>
                    <td>{item.affectedPeople}</td>
                    <td>
                      <EmergencyStatusBadge status={item.emergencyStatus} />
                    </td>
                    <td>
                      {item.activeAssignment ? (
                        <AssignmentStatusBadge status={item.activeAssignment.assignmentStatus} />
                      ) : (
                        <span className="badge badge-muted">Unassigned</span>
                      )}
                    </td>
                    <td>
                      <ResponderTrustBadge verified={item.responderVerified} />
                    </td>
                    <td className="mono">{formatUtcTimestamp(item.updatedAt)}</td>
                    <td>
                      <Link to={`/emergencies/${item.id}`} className="btn">
                        Inspect
                      </Link>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </section>
    </>
  );
};
