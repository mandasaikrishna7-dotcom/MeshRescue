# Database Infrastructure

PostgreSQL persistence configuration for `backend/rescue-api`. Schema creation and validation are managed automatically by Flyway (`backend/rescue-api/src/main/resources/db/migration/V1__initial_schema.sql`).

## Local PostgreSQL Setup

Option A — Docker:

```bash
docker run --name meshrescue-postgres \
  -e POSTGRES_DB=meshrescue \
  -e POSTGRES_USER=meshrescue \
  -e POSTGRES_PASSWORD=CHANGE_ME_LOCAL_DB_PASSWORD \
  -p 5432:5432 \
  -d postgres:16-alpine
```

Option B — Existing Local PostgreSQL Installation:

```sql
CREATE USER meshrescue WITH PASSWORD 'CHANGE_ME_LOCAL_DB_PASSWORD';
CREATE DATABASE meshrescue OWNER meshrescue;
```

## Health & Schema Verification

- Hibernate uses `spring.jpa.hibernate.ddl-auto: validate` alongside Flyway migrations on startup.
- Once `backend/rescue-api` starts, verify database connectivity via:
  - `GET /api/v1/health` (returns `"database": "UP"` when `SELECT 1` succeeds, HTTP `503` if degraded)
  - `GET /actuator/health` and `GET /actuator/health/readiness`
