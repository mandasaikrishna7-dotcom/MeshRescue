# Database Infrastructure

PostgreSQL 16 configuration for `backend/rescue-api`. Schema creation (`users`, `emergency_records`, `responder_profiles`, `sync_receipts`, `audit_events`) and validation (`ddl-auto: validate`) are managed automatically by Flyway (`backend/rescue-api/src/main/resources/db/migration/V1__initial_schema.sql`).

## Option A — Docker Compose (Recommended)

1. Copy `infrastructure/database/.env.example` to `infrastructure/database/.env` and set a strong `POSTGRES_PASSWORD`. Real `.env` files are excluded from Git.
2. Start PostgreSQL 16 with persistent volume `meshrescue_postgres_data` and `pg_isready` health check:

```bash
docker compose -f infrastructure/database/docker-compose.yml --env-file infrastructure/database/.env up -d
```

3. Verify container health:

```bash
docker compose -f infrastructure/database/docker-compose.yml ps
```

4. Stop without losing data vs. reset volume:

```bash
# Stop container while preserving meshrescue_postgres_data volume:
docker compose -f infrastructure/database/docker-compose.yml down

# Stop and permanently delete database volume:
docker compose -f infrastructure/database/docker-compose.yml down -v
```

## Option B — Local Native PostgreSQL 16

```sql
CREATE USER meshrescue WITH PASSWORD 'CHANGE_ME_LOCAL_DB_PASSWORD';
CREATE DATABASE meshrescue OWNER meshrescue;
```

## Health & Readiness Verification

Once `backend/rescue-api` starts:

- `GET /api/v1/health` executes `SELECT 1` and returns `"database": "UP"` (`200 OK`) or HTTP `503` (`"DEGRADED"`, `"database": "DOWN"`).
- `GET /actuator/health` and `GET /actuator/health/readiness` expose Spring Boot Actuator DB readiness probes.
