# MeshRescue Rescue API

Online synchronization and administrative backend service for the offline-first **MeshRescue** disaster response platform (`backend/rescue-api`).

> **Offline-First Guarantee**: The Android app (`frontend/android-app`) is the primary field application. SOS creation, Room SQLite persistence, BLE mesh discovery/GATT exchange, and Wi-Fi Direct bulk synchronization continue operating without internet connectivity or this backend. Gateway synchronization supplements offline workflows and **never** grants or replaces verified agency responder authority.

## Architecture

- **Tech Stack**: Java 21, Spring Boot 3.5.x, Maven, PostgreSQL 16, Spring Data JPA, Flyway, Spring Security (stateless JWT + BCrypt), Bean Validation, OpenAPI (`springdoc-openapi`), JUnit 5, Mockito, and H2 (PostgreSQL compatibility mode for tests).
- **Package Structure (`com.meshrescue.api`)**:
  - `config` — UTC clock and OpenAPI Bearer JWT configuration.
  - `common` — standardized `ApiErrorResponse`, domain exceptions, and `GlobalExceptionHandler` (no stack-trace leaks).
  - `security` — stateless JWT validation filter, `UserEntity`, `UserRole` (`CITIZEN`, `VOLUNTEER`, `ADMIN`), and BCrypt password encoder.
  - `emergency` — `EmergencyRecordEntity`, parameterized JPA `Specification` queries, and paginated emergency endpoints.
  - `responder` — `ResponderProfileEntity` and `ResponderVerificationStatus`.
  - `synchronization` — idempotent emergency sync ingestion, `SyncReceiptEntity`, and gateway status queries.
  - `audit` — immutable `AuditEventEntity` persistence via `AuditService`.
  - `health` — public service health check endpoint.

## Requirements

- **Java 21** (JDK 21+)
- **Maven 3.9+** (or Maven Wrapper configuration in `.mvn/wrapper`)
- **Docker & Docker Compose** (for local PostgreSQL 16 container)

## Environment Variables

Secrets and database credentials are never hardcoded. Configure these variables before running `dev` or `prod`:

| Variable | Required In | Description |
| :--- | :--- | :--- |
| `SPRING_PROFILES_ACTIVE` | `dev`, `prod` | Profile (`dev`, `test`, or `prod`; defaults to `dev`). |
| `SERVER_PORT` | Optional | HTTP port (defaults to `8080`). |
| `POSTGRES_DB` | Docker Compose | PostgreSQL database name (defaults to `meshrescue`). |
| `POSTGRES_USER` | Docker Compose | PostgreSQL username. |
| `POSTGRES_PASSWORD` | Docker Compose | PostgreSQL password. |
| `MESHRESCUE_DB_URL` | `dev`, `prod` | JDBC PostgreSQL URL (e.g. `jdbc:postgresql://localhost:5432/meshrescue`). |
| `MESHRESCUE_DB_USERNAME` | `dev`, `prod` | Database username. |
| `MESHRESCUE_DB_PASSWORD` | `dev`, `prod` | Database password. |
| `MESHRESCUE_JWT_SECRET` | All runtime APIs | HMAC-SHA256 signing key (minimum 32 bytes / 256 bits). |
| `MESHRESCUE_JWT_EXPIRATION_SECONDS` | Optional | Token lifetime in seconds (defaults to `3600`). |

See [`.env.example`](./.env.example) for a local template.

## PostgreSQL Setup (Local Development)

```powershell
cd backend\rescue-api
Copy-Item .env.example .env
# Edit .env with strong local credentials and JWT secret
docker compose --env-file .env up -d
```

Flyway (`classpath:db/migration`) automatically validates and applies `V1__initial_schema.sql` at startup (`users`, `emergency_records`, `responder_profiles`, `sync_receipts`, `audit_events`). Hibernate runs with `ddl-auto: validate`.

## Running Locally

```powershell
cd backend\rescue-api
mvn spring-boot:run "-Dspring-boot.run.profiles=dev"
```

OpenAPI documentation (enabled in `dev`, disabled in `prod`):
- Swagger UI: `http://localhost:8080/swagger-ui.html`
- OpenAPI JSON: `http://localhost:8080/v3/api-docs`

## Running Tests

Tests run against an in-memory **H2 database in PostgreSQL compatibility mode** with **Flyway enabled**, requiring no external PostgreSQL server:

```powershell
cd backend\rescue-api
mvn clean test
```

Full package verification:

```powershell
mvn clean verify
```

## API Endpoints (v1)

| Method & Path | Access | Description |
| :--- | :--- | :--- |
| `GET /api/v1/health` | Public | Returns service health and confirms offline-first Android primary mode. |
| `GET /api/v1/emergencies` | `VOLUNTEER`, `ADMIN` | Paginated emergency records (`severity`, `category`, `status`, `page`, `size <= 100`). |
| `GET /api/v1/emergencies/{id}` | `VOLUNTEER`, `ADMIN` | Fetch single emergency record by UUID; logs audit event. |
| `POST /api/v1/sync/emergencies` | `CITIZEN`, `VOLUNTEER`, `ADMIN` | Idempotent sync keyed by `(originMessageId, originDeviceId)`. Returns `201 ACCEPTED`, `200 DUPLICATE`, or `409` on cross-device `originMessageId` collision. |
| `GET /api/v1/sync/status/{messageId}` | `CITIZEN`, `VOLUNTEER`, `ADMIN` | Returns gateway `sync_receipts` state (`SYNCED_TO_GATEWAY`) for `messageId`. |

## Security & Trust Boundaries

- **No Unrestricted Emergency Reads**: `GET /api/v1/emergencies` and `GET /api/v1/emergencies/{id}` reject unauthenticated calls (`401`) and ordinary `CITIZEN` tokens (`403`).
- **Sync != Responder Verification**: `POST /api/v1/sync/emergencies` records `SyncStatus.SYNCED_TO_GATEWAY`, leaves `emergencyStatus` at `SAVED_LOCALLY`, and returns `responderVerified = false`. Only cryptographic agency certificates verified on devices grant responder authority.
- **No Fake Credentials**: No agency private keys, responder certificates, passwords, or JWT secrets are bundled or generated by the backend.
- **Audit Logging**: Synchronization outcomes and responder/admin record queries write immutable `audit_events` rows.
