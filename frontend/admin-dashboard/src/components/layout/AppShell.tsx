import React, { useEffect, useState } from "react";
import { NavLink, useLocation, useNavigate } from "react-router-dom";
import {
  Activity,
  AlertOctagon,
  LayoutDashboard,
  Lock,
  LogOut,
  Menu,
  Settings,
  ShieldCheck,
  UserPlus,
  X,
} from "lucide-react";
import { describeApiTarget } from "../../config/runtimeConfig";
import { useAuth } from "../../context/AuthContext";

interface HealthProbeState {
  status: "checking" | "up" | "unreachable";
  database: string | null;
  serviceName: string | null;
}

const ROUTE_TITLES: Array<{ match: (path: string) => boolean; title: string }> = [
  { match: (p) => p === "/", title: "Operations Overview" },
  { match: (p) => p === "/emergencies", title: "Emergency Requests" },
  { match: (p) => p.startsWith("/emergencies/"), title: "Emergency Record Detail" },
  { match: (p) => p === "/users", title: "User Provisioning" },
  { match: (p) => p === "/login", title: "Operator Sign In" },
  { match: (p) => p === "/settings", title: "API & Gateway Settings" },
];

export const AppShell: React.FC<{ children: React.ReactNode }> = ({ children }) => {
  const { apiClient, apiBaseUrl, isAuthenticated, session, signOut } = useAuth();
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [health, setHealth] = useState<HealthProbeState>({
    status: "checking",
    database: null,
    serviceName: null,
  });
  const location = useLocation();
  const navigate = useNavigate();

  const pageTitle =
    ROUTE_TITLES.find((item) => item.match(location.pathname))?.title ?? "MeshRescue Admin";

  useEffect(() => {
    setDrawerOpen(false);
  }, [location.pathname]);

  useEffect(() => {
    const controller = new AbortController();
    setHealth((prev) => ({ ...prev, status: "checking" }));
    apiClient
      .getHealth(controller.signal)
      .then((res) => {
        setHealth({
          status: res.status === "UP" ? "up" : "unreachable",
          database: res.database ?? null,
          serviceName: res.service,
        });
      })
      .catch((error: unknown) => {
        if (error instanceof DOMException && error.name === "AbortError") {
          return;
        }
        setHealth({ status: "unreachable", database: null, serviceName: null });
      });
    return () => controller.abort();
  }, [apiClient, apiBaseUrl]);

  const handleKeyDown = (event: React.KeyboardEvent) => {
    if (event.key === "Escape" && drawerOpen) {
      setDrawerOpen(false);
    }
  };

  return (
    <div className="app-shell" onKeyDown={handleKeyDown}>
      <div
        className={`sidebar-backdrop ${drawerOpen ? "open" : ""}`}
        aria-hidden={!drawerOpen}
        onClick={() => setDrawerOpen(false)}
      />
      <aside
        id="primary-sidebar"
        className={`sidebar ${drawerOpen ? "open" : ""}`}
        aria-label="Primary navigation"
      >
        <div className="sidebar-brand">
          <div className="brand-mark" aria-hidden="true">
            MR
          </div>
          <div style={{ flex: 1 }}>
            <div className="brand-title">MeshRescue</div>
            <div className="brand-subtitle">Admin Operations</div>
          </div>
          {drawerOpen ? (
            <button
              type="button"
              className="mobile-menu-btn"
              aria-label="Close navigation menu"
              onClick={() => setDrawerOpen(false)}
            >
              <X size={18} aria-hidden="true" />
            </button>
          ) : null}
        </div>

        <nav className="sidebar-nav">
          <NavLink to="/" end className={({ isActive }) => `nav-link ${isActive ? "active" : ""}`}>
            <LayoutDashboard size={18} aria-hidden="true" />
            <span>Overview</span>
          </NavLink>
          <NavLink
            to="/emergencies"
            className={({ isActive }) => `nav-link ${isActive ? "active" : ""}`}
          >
            <AlertOctagon size={18} aria-hidden="true" />
            <span>Emergency Requests</span>
          </NavLink>
          {isAuthenticated && session?.role === "ADMIN" ? (
            <NavLink
              to="/users"
              className={({ isActive }) => `nav-link ${isActive ? "active" : ""}`}
            >
              <UserPlus size={18} aria-hidden="true" />
              <span>User Provisioning</span>
            </NavLink>
          ) : null}
          <NavLink to="/login" className={({ isActive }) => `nav-link ${isActive ? "active" : ""}`}>
            <Lock size={18} aria-hidden="true" />
            <span>Sign In</span>
          </NavLink>
          <NavLink
            to="/settings"
            className={({ isActive }) => `nav-link ${isActive ? "active" : ""}`}
          >
            <Settings size={18} aria-hidden="true" />
            <span>Settings / API</span>
          </NavLink>
        </nav>

        <div className="sidebar-footer">
          <div>Offline-first primary architecture.</div>
          <div style={{ marginTop: "0.35rem" }}>
            Target: <span className="mono">{describeApiTarget(apiBaseUrl)}</span>
          </div>
        </div>
      </aside>

      <div className="main-column">
        <header className="topbar">
          <div className="topbar-left">
            <button
              type="button"
              className="mobile-menu-btn"
              aria-label="Toggle navigation menu"
              aria-expanded={drawerOpen}
              aria-controls="primary-sidebar"
              onClick={() => setDrawerOpen((prev) => !prev)}
            >
              <Menu size={18} aria-hidden="true" />
            </button>
            <h1 className="topbar-title">{pageTitle}</h1>
          </div>

          <div className="topbar-right">
            <span
              className={`badge ${
                health.status === "up"
                  ? "badge-teal"
                  : health.status === "checking"
                    ? "badge-blue"
                    : "badge-red"
              }`}
              title={
                health.serviceName
                  ? `${health.serviceName} (DB: ${health.database ?? "unknown"})`
                  : "Backend health status"
              }
            >
              <Activity size={14} aria-hidden="true" />
              {health.status === "up"
                ? `API UP${health.database ? ` · DB ${health.database}` : ""}`
                : health.status === "checking"
                  ? "API Checking"
                  : "API Unreachable"}
            </span>

            {isAuthenticated && session ? (
              <>
                <span className="badge badge-blue">
                  <ShieldCheck size={14} aria-hidden="true" />
                  {session.email} ({session.role})
                </span>
                <button
                  type="button"
                  className="btn"
                  onClick={() => {
                    signOut();
                    navigate("/login");
                  }}
                >
                  <LogOut size={15} aria-hidden="true" />
                  Sign out
                </button>
              </>
            ) : (
              <NavLink to="/login" className="btn">
                <Lock size={15} aria-hidden="true" />
                Sign in
              </NavLink>
            )}
          </div>
        </header>

        <main className="page-content">{children}</main>
      </div>
    </div>
  );
};
