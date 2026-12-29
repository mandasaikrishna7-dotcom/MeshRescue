import React from "react";
import { Link, Navigate, useLocation } from "react-router-dom";
import { StatusBanner } from "../common/StateBanner";
import { useAuth } from "../../context/AuthContext";
import type { UserRole } from "../../types/api";

export const ProtectedRoute: React.FC<{
  children: React.ReactNode;
  allowedRoles?: UserRole[];
}> = ({ children, allowedRoles }) => {
  const { isAuthenticated, session } = useAuth();
  const location = useLocation();

  if (!isAuthenticated || !session) {
    return <Navigate to="/login" replace state={{ from: location.pathname + location.search }} />;
  }

  if (allowedRoles && !allowedRoles.includes(session.role)) {
    return (
      <section className="panel" aria-label="Insufficient permissions">
        <StatusBanner variant="error" title="Administrator Access Required">
          Your signed-in role ({session.role}) does not have permission to access this route.
        </StatusBanner>
        <div style={{ marginTop: "1rem" }}>
          <Link to="/" className="btn">
            Return to Overview
          </Link>
        </div>
      </section>
    );
  }

  return <>{children}</>;
};
