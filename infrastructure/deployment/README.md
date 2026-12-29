# Local End-to-End Integration Guide

MeshRescue operates offline-first on Android (Room SQLite + BLE + Wi-Fi Direct). The online stack (`PostgreSQL` + `backend/rescue-api` + `frontend/admin-dashboard`) adds gateway synchronization and command-center visibility when internet connectivity is present.

## 1. Start PostgreSQL

Follow [infrastructure/database/README.md](../database/README.md) to run PostgreSQL 16 on `localhost:5432` with database `meshrescue`.

## 2. Configure and Start Backend (`backend/rescue-api`)

Use `backend/rescue-api/.env.example` as a template (no default passwords or hardcoded secrets exist):

```powershell
$env:MESHRESCUE_DB_URL = "jdbc:postgresql://localhost:5432/meshrescue"
$env:MESHRESCUE_DB_USERNAME = "meshrescue"
$env:MESHRESCUE_DB_PASSWORD = "<your-db-password>"
$env:MESHRESCUE_JWT_SECRET = "<at-least-32-byte-random-secret>"
$env:MESHRESCUE_BOOTSTRAP_ADMIN_EMAIL = "admin@meshrescue.local"
$env:MESHRESCUE_BOOTSTRAP_ADMIN_PASSWORD = "<strong-admin-password>"
$env:MESHRESCUE_CORS_ALLOWED_ORIGINS = "http://localhost:5173,http://127.0.0.1:5173"

cd backend/rescue-api
mvn spring-boot:run
```

Verify readiness:
- `GET http://localhost:8080/api/v1/health` -> `200 OK` with `"status": "UP"` and `"database": "UP"`.
- `GET http://localhost:8080/actuator/health` -> `200 OK`.

## 3. Start Admin Dashboard (`frontend/admin-dashboard`)

```bash
cd frontend/admin-dashboard
npm install
npm run dev
```

Open `http://localhost:5173`, sign in on `/login` with the bootstrapped `ADMIN` credentials, optionally provision `VOLUNTEER` or `CITIZEN` accounts on `/users`, and monitor synced emergencies on `/` and `/emergencies`.

## 4. Connect Android App (`frontend/android-app`)

Debug builds allow cleartext HTTP to emulator loopback `10.0.2.2`, `localhost`, and `127.0.0.1` via `app/src/debug/res/xml/network_security_config.xml` while release builds require HTTPS.

1. Open **Settings & Network** -> **Backend Gateway Sync & Auth**.
2. Set Gateway Base URL:
   - Android Emulator: `http://10.0.2.2:8080`
   - Physical device over ADB reverse (`adb reverse tcp:8080 tcp:8080`): `http://127.0.0.1:8080`
3. Tap **Save URL** and **Check Health**.
4. Tap **Register Citizen** (or **Sign In** with a provisioned account). The issued JWT is stored encrypted via `AndroidKeyStore` AES-256-GCM and pending offline SOS records automatically schedule for upload.
