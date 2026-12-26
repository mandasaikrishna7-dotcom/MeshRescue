# MeshRescue

MeshRescue is an offline-first disaster emergency response platform designed to maintain communication, situational awareness, and rescue coordination when conventional cellular and internet infrastructure is degraded or unavailable.

## Repository Structure

```text
MeshRescue/
├── frontend/
│   ├── android-app/          # Offline-first Kotlin + Jetpack Compose Android client
│   └── admin-dashboard/      # Future web command & dispatch dashboard
├── backend/
│   └── rescue-api/           # Future backend API & synchronization services
├── infrastructure/
│   ├── database/             # Database schemas, migrations, and seed configurations
│   └── deployment/           # Containerization, orchestration, and deployment configs
├── docs/
│   ├── architecture/         # System and mesh networking architecture docs
│   ├── api/                  # API specifications and sync contracts
│   ├── database/             # Data models and offline-sync schema docs
│   └── testing/              # Test plans, field simulation, and QA guides
└── scripts/                  # Developer tooling, build, and automation scripts
```

## Planned Architecture

1. **Offline-First Field Client (`frontend/android-app`)**
   - Built with Kotlin and Jetpack Compose for first responders and civilians in disaster zones.
   - Stores SOS alerts, incident reports, and resource requests locally and synchronizes peer-to-peer over local mesh transports when connectivity is absent, opportunistically syncing upstream once a gateway or internet link is reached.

2. **Rescue Synchronization Backend (`backend/rescue-api`)**
   - Central ingestion, deduplication, and synchronization API for relaying field incidents, responder telemetry, and status updates between mesh gateways, field clients, and command centers.

3. **Command & Dispatch Dashboard (`frontend/admin-dashboard`)**
   - Web-based operational console for emergency coordinators to visualize live incident maps, prioritize SOS beacons, allocate rescue teams, and monitor network health.

4. **Infrastructure & Operations (`infrastructure/`)**
   - Reproducible database setup, spatial indexing, and deployment pipelines for cloud and on-premise emergency command posts.

## Getting Started (Android App)

```powershell
cd frontend\android-app
.\gradlew assembleDebug
```
