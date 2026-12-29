# MeshRescue Deployment & Local End-to-End Runbook

MeshRescue operates offline-first on Android (Room SQLite + BLE + Wi-Fi Direct). The online gateway stack (`PostgreSQL 16` + `backend/rescue-api` + `frontend/admin-dashboard`) adds centralized synchronization and command-center visibility when internet connectivity is available.

---

## Prerequisites

- **Database**: Docker Desktop / Docker Engine (with Docker Compose v2) **or** a local PostgreSQL 16 server.
- **Backend**: Java 21 + Maven (cached wrapper `mvn.cmd` or system `mvn`).
- **Admin Dashboard**: Node.js 20+ and npm.

---

## 1. PostgreSQL Startup

Copy the secret-free template and set a local database password:

```powershell
Copy-Item infrastructure/database/.env.example infrastructure/database/.env
# Edit infrastructure/database/.env and set POSTGRES_PASSWORD
docker compose -f infrastructure/database/docker-compose.yml --env-file infrastructure/database/.env up -d
```

Wait until `docker compose -f infrastructure/database/docker-compose.yml ps` reports `(healthy)`.

---

## 2. Backend Startup & Initial Admin Provisioning (`backend/rescue-api`)

Configure required environment variables (never use hardcoded secrets or default passwords):

```powershell
$env:SERVER_PORT = "8080"
$env:SPRING_PROFILES_ACTIVE = "dev"
$env:MESHRESCUE_DB_URL = "jdbc:postgresql://localhost:5432/meshrescue"
$env:MESHRESCUE_DB_USERNAME = "meshrescue"
$env:MESHRESCUE_DB_PASSWORD = "<your-postgres-password>"
$env:MESHRESCUE_JWT_SECRET = "<at-least-32-byte-random-secret>"
$env:MESHRESCUE_BOOTSTRAP_ADMIN_EMAIL = "admin@meshrescue.local"
$env:MESHRESCUE_BOOTSTRAP_ADMIN_PASSWORD = "<strong-admin-password>"
$env:MESHRESCUE_CORS_ALLOWED_ORIGINS = "http://localhost:5173,http://127.0.0.1:5173"

cd backend/rescue-api
mvn spring-boot:run
```

Alternatively, run both PostgreSQL and `rescue-api` together via `infrastructure/deployment/docker-compose.yml` after creating `infrastructure/deployment/.env` from `infrastructure/deployment/.env.example`:

```bash
docker compose -f infrastructure/deployment/docker-compose.yml --env-file infrastructure/deployment/.env up -d --build
```

On startup:
- Flyway executes `V1__initial_schema.sql` against PostgreSQL.
- Hibernate validates every JPA entity (`ddl-auto: validate`).
- `InitialAdminBootstrap` idempotently provisions the configured `ADMIN` account (fails fast if only one of email/password is provided or password `< 8` characters).

---

## 3. Live API Verification

Run [verify-live.ps1](file:///c:/Users/manda/OneDrive/Desktop/meshrescue/infrastructure/deployment/verify-live.ps1) against the running PostgreSQL-backed API:

```powershell
.\infrastructure\deployment\verify-live.ps1 -BaseUrl "http://localhost:8080"
```

Checks performed (without echoing passwords or JWTs):
- `GET /api/v1/health` (`database: "UP"`) and `GET /actuator/health` (`status: "UP"`)
- Unauthenticated `/api/v1/emergencies` (`401`) and bad password login (`401`)
- `POST /api/v1/auth/login` as `ADMIN`, `GET /api/v1/auth/me`, `GET /api/v1/emergencies`
- `ADMIN`-only `POST /api/v1/auth/users` provisioning (`201`)
- Citizen registration (`POST /api/v1/auth/register`) and `403` enforcement on `/api/v1/emergencies` and `/api/v1/auth/users`

---

## 4. Admin Dashboard Startup (`frontend/admin-dashboard`)

```bash
cd frontend/admin-dashboard
npm install
npm run dev
```

Open `http://localhost:5173/login`. Vite proxies `/api` to `http://localhost:8080` by default (override via `VITE_DEV_PROXY_TARGET`), or configure a custom URL on `/settings` using backend CORS (`MESHRESCUE_CORS_ALLOWED_ORIGINS`).

---

## 5. Android App Connection (`frontend/android-app`)

Debug builds allow cleartext HTTP to emulator loopback `10.0.2.2`, `localhost`, and `127.0.0.1` via `app/src/debug/res/xml/network_security_config.xml` (release builds enforce HTTPS).

1. In **Settings & Network** -> **Backend Gateway Sync & Auth**, enter `http://10.0.2.2:8080` (emulator) or `http://127.0.0.1:8080` (with `adb reverse tcp:8080 tcp:8080`).
2. Tap **Save URL** -> **Check Health** -> **Register Citizen** or **Sign In**.

---

## 6. Shutdown & Restart

```powershell
# Stop dashboard (Ctrl+C in npm run dev) and backend (Ctrl+C in mvn spring-boot:run)
# Stop PostgreSQL container while keeping persistent volume:
docker compose -f infrastructure/database/docker-compose.yml down

# Restart PostgreSQL and backend later (existing users and emergency records persist):
docker compose -f infrastructure/database/docker-compose.yml --env-file infrastructure/database/.env up -d
```

---

## 7. Troubleshooting

- **Backend fails with `POSTGRES_PASSWORD` or `MESHRESCUE_JWT_SECRET` error**: Ensure `.env` / environment variables are exported and `MESHRESCUE_JWT_SECRET` is at least 32 UTF-8 bytes.
- **Port 5432 already in use**: Set `POSTGRES_PORT=5433` in `.env` and update `MESHRESCUE_DB_URL` accordingly.
- **InitialAdminBootstrap fails at startup**: Both `MESHRESCUE_BOOTSTRAP_ADMIN_EMAIL` and `MESHRESCUE_BOOTSTRAP_ADMIN_PASSWORD` (>= 8 chars) must be set together, or leave both blank.
- **Dashboard receives CORS error on direct URL**: Ensure the dashboard origin (`http://localhost:5173`) is listed in `MESHRESCUE_CORS_ALLOWED_ORIGINS`, or leave **Rescue API Base URL** blank in `/settings` to use Vite's `/api` proxy.
