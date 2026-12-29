import React from "react";
import { Link } from "react-router-dom";
import { StatusBanner } from "../components/common/StateBanner";

export const NotFoundPage: React.FC = () => (
  <section className="panel">
    <StatusBanner variant="warning" title="Page Not Found">
      The requested dashboard route does not exist.
    </StatusBanner>
    <div style={{ marginTop: "1rem", display: "flex", gap: "0.75rem" }}>
      <Link to="/" className="btn btn-primary">
        Go to Overview
      </Link>
      <Link to="/settings" className="btn">
        Open Settings
      </Link>
    </div>
  </section>
);
