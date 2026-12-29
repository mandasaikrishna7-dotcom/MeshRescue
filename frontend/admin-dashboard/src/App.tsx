import React from "react";
import { Route, Routes } from "react-router-dom";
import { ProtectedRoute } from "./components/auth/ProtectedRoute";
import { AppShell } from "./components/layout/AppShell";
import { AuthProvider } from "./context/AuthContext";
import { DashboardOverviewPage } from "./pages/DashboardOverviewPage";
import { EmergenciesListPage } from "./pages/EmergenciesListPage";
import { EmergencyDetailPage } from "./pages/EmergencyDetailPage";
import { LoginPage } from "./pages/LoginPage";
import { NotFoundPage } from "./pages/NotFoundPage";
import { SettingsPage } from "./pages/SettingsPage";
import { UserManagementPage } from "./pages/UserManagementPage";

export const AppRoutes: React.FC = () => (
  <AppShell>
    <Routes>
      <Route
        path="/"
        element={
          <ProtectedRoute>
            <DashboardOverviewPage />
          </ProtectedRoute>
        }
      />
      <Route
        path="/emergencies"
        element={
          <ProtectedRoute>
            <EmergenciesListPage />
          </ProtectedRoute>
        }
      />
      <Route
        path="/emergencies/:id"
        element={
          <ProtectedRoute>
            <EmergencyDetailPage />
          </ProtectedRoute>
        }
      />
      <Route
        path="/users"
        element={
          <ProtectedRoute allowedRoles={["ADMIN"]}>
            <UserManagementPage />
          </ProtectedRoute>
        }
      />
      <Route path="/login" element={<LoginPage />} />
      <Route path="/settings" element={<SettingsPage />} />
      <Route path="*" element={<NotFoundPage />} />
    </Routes>
  </AppShell>
);

export const App: React.FC = () => (
  <AuthProvider>
    <AppRoutes />
  </AuthProvider>
);

export default App;
