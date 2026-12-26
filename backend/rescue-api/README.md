# MeshRescue Rescue API

Planned backend service responsible for emergency data ingestion, conflict-free synchronization, and dispatch coordination.

## Intended Purpose

- Receive and deduplicate incident reports, SOS payloads, and telemetry forwarded from mesh gateways and online clients.
- Synchronize state updates back to field devices when intermittent connectivity is restored.
- Expose authenticated REST/WebSocket APIs for the Admin Dashboard (`frontend/admin-dashboard`) and authorized rescue agencies.
- Manage persistence, geospatial queries, and audit logging in coordination with `infrastructure/database`.
