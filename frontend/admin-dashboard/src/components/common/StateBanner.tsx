import React from "react";
import { AlertTriangle, CheckCircle2, Info, Loader2, RefreshCw } from "lucide-react";

export const LoadingState: React.FC<{ message?: string }> = ({
  message = "Querying MeshRescue backend...",
}) => (
  <div className="banner banner-info" role="status" aria-live="polite">
    <Loader2 size={18} aria-hidden="true" />
    <span>{message}</span>
  </div>
);

export const EmptyState: React.FC<{ title: string; description: string }> = ({
  title,
  description,
}) => (
  <div className="banner banner-info" role="status">
    <Info size={18} aria-hidden="true" />
    <div>
      <strong>{title}</strong>
      <div className="field-hint">{description}</div>
    </div>
  </div>
);

export const ErrorState: React.FC<{
  title?: string;
  message: string;
  onRetry?: () => void;
}> = ({ title = "Backend request failed", message, onRetry }) => (
  <div className="banner banner-error" role="alert">
    <AlertTriangle size={18} aria-hidden="true" />
    <div style={{ flex: 1 }}>
      <strong>{title}</strong>
      <div>{message}</div>
      {onRetry ? (
        <div style={{ marginTop: "0.65rem" }}>
          <button type="button" className="btn" onClick={onRetry}>
            <RefreshCw size={15} aria-hidden="true" />
            Retry
          </button>
        </div>
      ) : null}
    </div>
  </div>
);

export const StatusBanner: React.FC<{
  variant: "info" | "warning" | "error" | "success";
  title: string;
  children?: React.ReactNode;
}> = ({ variant, title, children }) => {
  const Icon = variant === "success" ? CheckCircle2 : variant === "info" ? Info : AlertTriangle;
  return (
    <div className={`banner banner-${variant}`} role={variant === "error" ? "alert" : "status"}>
      <Icon size={18} aria-hidden="true" />
      <div>
        <strong>{title}</strong>
        {children ? <div style={{ marginTop: "0.2rem" }}>{children}</div> : null}
      </div>
    </div>
  );
};
