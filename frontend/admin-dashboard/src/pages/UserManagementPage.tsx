import React, { useState } from "react";
import { UserPlus } from "lucide-react";
import { ErrorState, StatusBanner } from "../components/common/StateBanner";
import { useAuth } from "../context/AuthContext";
import { ApiClientError } from "../services/apiClient";
import type { UserProfileResponse, UserRole } from "../types/api";

const ROLES: UserRole[] = ["VOLUNTEER", "CITIZEN", "ADMIN"];

export const UserManagementPage: React.FC = () => {
  const { apiClient } = useAuth();
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [role, setRole] = useState<UserRole>("VOLUNTEER");
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [createdUser, setCreatedUser] = useState<UserProfileResponse | null>(null);

  const handleSubmit = async (event: React.FormEvent) => {
    event.preventDefault();
    setSubmitting(true);
    setError(null);
    setCreatedUser(null);
    try {
      const response = await apiClient.createUser({
        email: email.trim(),
        password,
        role,
      });
      setCreatedUser(response);
      setEmail("");
      setPassword("");
    } catch (err: unknown) {
      setError(
        err instanceof ApiClientError ? err.message : "Failed to provision user account.",
      );
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <section className="panel" aria-labelledby="provision-user-heading">
      <div className="panel-header">
        <h2 id="provision-user-heading" className="panel-title">
          <UserPlus size={17} aria-hidden="true" style={{ verticalAlign: "text-bottom" }} />{" "}
          Administrator User Provisioning (`POST /api/v1/auth/users`)
        </h2>
      </div>

      <StatusBanner variant="info" title="Administrator-Only Account Creation">
        Only signed-in `ADMIN` accounts can provision `VOLUNTEER` or `ADMIN` accounts. Passwords
        must be at least 8 characters and are hashed server-side with BCrypt.
      </StatusBanner>

      <form
        onSubmit={handleSubmit}
        style={{ display: "flex", flexDirection: "column", gap: "1rem", marginTop: "1rem" }}
      >
        <div className="filter-bar">
          <div className="field-group">
            <label htmlFor="provision-email" className="field-label">
              Email Address
            </label>
            <input
              id="provision-email"
              type="email"
              className="input"
              placeholder="responder@meshrescue.org"
              value={email}
              onChange={(e) => setEmail(e.target.value)}
              disabled={submitting}
              required
            />
          </div>

          <div className="field-group">
            <label htmlFor="provision-password" className="field-label">
              Initial Password (min 8 chars)
            </label>
            <input
              id="provision-password"
              type="password"
              className="input"
              minLength={8}
              value={password}
              onChange={(e) => setPassword(e.target.value)}
              disabled={submitting}
              required
            />
          </div>

          <div className="field-group">
            <label htmlFor="provision-role" className="field-label">
              Assigned Role
            </label>
            <select
              id="provision-role"
              className="select"
              value={role}
              onChange={(e) => setRole(e.target.value as UserRole)}
              disabled={submitting}
            >
              {ROLES.map((item) => (
                <option key={item} value={item}>
                  {item}
                </option>
              ))}
            </select>
          </div>
        </div>

        {error ? <ErrorState title="Provisioning failed" message={error} /> : null}

        {createdUser ? (
          <StatusBanner variant="success" title="User Provisioned">
            Created {createdUser.role} account for{" "}
            <span className="mono">{createdUser.email}</span> (ID:{" "}
            <span className="mono">{createdUser.userId}</span>).
          </StatusBanner>
        ) : null}

        <div>
          <button type="submit" className="btn btn-primary" disabled={submitting}>
            <UserPlus size={15} aria-hidden="true" />
            {submitting ? "Provisioning..." : "Create user account"}
          </button>
        </div>
      </form>
    </section>
  );
};
