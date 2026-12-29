import React from "react";

export type MetricAccent = "critical" | "amber" | "teal" | "blue";

export interface MetricCardProps {
  label: string;
  value: string | number | null;
  subtext?: string;
  loading?: boolean;
  unavailableReason?: string | null;
  accent?: MetricAccent;
  icon?: React.ReactNode;
}

export const MetricCard: React.FC<MetricCardProps> = ({
  label,
  value,
  subtext,
  loading = false,
  unavailableReason = null,
  accent = "blue",
  icon,
}) => {
  const accentClass = `metric-card-${accent}`;
  const isUnavailable = Boolean(unavailableReason) || (!loading && value === null);

  return (
    <section className={`metric-card ${accentClass}`} aria-label={label}>
      <div className="metric-label">
        <span>{label}</span>
        {icon}
      </div>
      <div className="metric-value">
        {loading ? "Loading..." : isUnavailable ? "Unavailable" : value}
      </div>
      {unavailableReason ? (
        <div className="metric-subtext">{unavailableReason}</div>
      ) : subtext ? (
        <div className="metric-subtext">{subtext}</div>
      ) : null}
    </section>
  );
};
