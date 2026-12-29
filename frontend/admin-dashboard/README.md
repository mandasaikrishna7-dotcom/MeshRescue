# MeshRescue Admin Dashboard

Web operations dashboard for the offline-first MeshRescue disaster response platform, consuming `backend/rescue-api`.

## Offline-First & Trust Architecture

- Citizen SOS creation, Room storage, BLE, and Wi-Fi Direct mesh relaying operate independently of this web application and internet connectivity.
- Records displayed in this dashboard come exclusively from `backend/rescue-api` endpoints when devices synchronize with the online gateway.
- `responderVerified` reflects genuine responder trust state: a `SYNCED_TO_GATEWAY` backend receipt alone is displayed as unverified for responder dispatch.

## Implemented Backend Integration

This dashboard strictly uses only existing `backend/rescue-api` endpoints:

- `GET /api/v1/health` (public, includes database readiness)
- `POST /api/v1/auth/login` (public email/password authentication returning Bearer JWT)
- `GET /api/v1/auth/me` (authenticated principal inspection)
- `POST /api/v1/auth/users` (authenticated `ADMIN` account provisioning)
- `GET /api/v1/emergencies` (authenticated `VOLUNTEER` or `ADMIN` JWT)
- `GET /api/v1/emergencies/{id}` (authenticated `VOLUNTEER` or `ADMIN` JWT)
- `GET /api/v1/sync/status/{messageId}` (authenticated `CITIZEN`, `VOLUNTEER`, or `ADMIN` JWT)

> **Authentication:** The Login page authenticates operators (`VOLUNTEER` or `ADMIN`) against `POST /api/v1/auth/login` and stores session credentials only in `sessionStorage`, revalidating via `GET /api/v1/auth/me` and enforcing expiry automatically.

## Project Structure

```text
frontend/admin-dashboard/
├── index.html
├── package.json
├── tsconfig.json
├── vite.config.ts
├── vitest.config.ts
└── src/
    ├── App.tsx
    ├── main.tsx
    ├── config/runtimeConfig.ts
    ├── context/AuthContext.tsx
    ├── services/
    │   ├── apiClient.ts
    │   └── authService.ts
    ├── types/api.ts
    ├── styles/global.css
    ├── components/
    │   ├── auth/ProtectedRoute.tsx
    │   ├── common/
    │   └── layout/AppShell.tsx
    ├── pages/
    │   ├── DashboardOverviewPage.tsx
    │   ├── EmergenciesListPage.tsx
    │   ├── EmergencyDetailPage.tsx
    │   ├── LoginPage.tsx
    │   ├── SettingsPage.tsx
    │   └── NotFoundPage.tsx
    └── test/
```

## Installation & Development

Prerequisites: Node.js 20+ and npm.

```bash
cd frontend/admin-dashboard
npm install
npm run dev
```

By default, Vite serves the dashboard on `http://localhost:5173` and proxies `/api` requests to `http://localhost:8080` (`VITE_DEV_PROXY_TARGET` can override this target).

You can also configure a custom API base URL at build time via `VITE_API_BASE_URL` or at runtime on the **Settings / API** page (`/settings`). Note that direct cross-origin requests require CORS headers at your gateway or reverse proxy.

## Testing & Production Build

```bash
npm test
npm run typecheck
npm run build
```
