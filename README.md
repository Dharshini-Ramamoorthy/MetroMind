# MetroMind KMRL — Train Induction Planning & Scheduling System

[![Spring Boot](https://img.shields.io/badge/Spring_Boot-3.3.4-6DB33F?style=for-the-badge&logo=spring-boot&logoColor=white)](https://spring.io/projects/spring-boot)
[![Spring Cloud](https://img.shields.io/badge/Spring_Cloud-2023.0.3-6DB33F?style=for-the-badge&logo=spring&logoColor=white)](https://spring.io/projects/spring-cloud)
[![React](https://img.shields.io/badge/React-18.3.1-61DAFB?style=for-the-badge&logo=react&logoColor=black)](https://reactjs.org/)
[![Vite](https://img.shields.io/badge/Vite-6.1.0-646CFF?style=for-the-badge&logo=vite&logoColor=white)](https://vitejs.dev/)
[![Java](https://img.shields.io/badge/Java-17-ED8B00?style=for-the-badge&logo=openjdk&logoColor=white)](https://www.oracle.com/java/)

MetroMind KMRL is a **train induction planning, scheduling, and fleet-planning decision-support system** for Kochi Metro Rail Limited (KMRL). It combines a Spring Cloud microservices backend, a FastAPI/XGBoost demand-forecasting service, and a React operations planning dashboard to assist Operations Controllers (OC), Maintenance Depot Supervisors (MDS), and System Approvers (SADA) with timetable drafting, train-to-trip assignment, fitness/maintenance gating, and multi-level approval workflows.

> **Scope Note:** MetroMind is a **planning and decision-support platform**, not a live wayside signalling, CBTC, or real-time GPS train-control system. Demand forecasts are currently trained on synthetic ridership data (`forecast-service/generate_synthetic_data.py`), and `forecast-service/headway_drl.py` is a standalone PPO reinforcement-learning prototype kept separate from the active XGBoost/schedule pipeline.

---

## 🏗️ Repository Architecture & Ports

Ports below match [docker-compose.yml](docker-compose.yml):

```text
MetroMind/
├── api-gateway/            # Spring Cloud Gateway (Port 8080) - Routing, CORS & JWT Auth
├── eureka-server/          # Netflix Eureka Service Registry (Port 8761)
├── user-service/           # User authentication & RBAC management (Port 8081, Oracle DB)
├── alert-service/          # Alert polling & audit logging (Port 8082, MongoDB alert_db)
├── report-service/         # Operational metrics & summary reports (Port 8083, MongoDB reports_db)
├── maintenance-service/    # Maintenance tickets, CoF & fitness gating (Port 8084, MongoDB maintenance_db)
├── fleet-service/          # Train set health, mileage & yard management (Port 8085, MongoDB kmrl_fleet_db)
├── schedule-service/       # Timetable generation, safety validation & assignment (Port 8086, MongoDB kmrl_schedule_db)
├── approver-service/       # Multi-level approval workflows (Port 8088, MongoDB kmrl_approver_db)
├── forecast-service/       # FastAPI + XGBoost demand forecasting (Port 8002, MongoDB kmrl_forecast_db)
└── frontend/               # React 18 + Vite + Tailwind CSS Planning Dashboard (Port 5173 / 80)
```

---

## 🚀 Key Features

### Backend (Spring Boot & FastAPI Microservices)
- **Service Discovery & Gateway:** Centralized registration via Netflix Eureka (`8761`) and routing/JWT validation at `api-gateway` (`8080`).
- **Role-Based Access Control (RBAC):** Single shared internal secret (`GATEWAY_INTERNAL_SECRET` sent via `X-Gateway-Secret`) and forwarded identity headers (`X-User-Id`, `X-User-Role`) across `SADA`, `OC`, `MDS`, `USER`, and `SYSTEM` roles.
- **Schedule Generation & Safety Validation:** Headway floor, track/platform occupancy, turnaround, and maintenance-ticket exclusion checks with draft-and-activate regeneration, per-date in-memory `ReentrantLock`, and a MongoDB-backed distributed lock (`schedule_generation_locks` with TTL expiry and holder-scoped release). Note: the MongoDB lock protects multi-instance deployments in normal operation, though it does not guarantee strict mutual exclusion under network partition or severe clock skew.
- **Demand Forecasting (Synthetic-Trained XGBoost):** `forecast-service` generates 30-minute corridor demand profiles and schedules nightly (`23:00 Asia/Kolkata`, 2-day lead time) via APScheduler with per-trip submission tracking (partial failures are retried without re-submitting already-accepted trips, and `reforecast_midday` guards against duplicate complete batches); `schedule-service` falls back visibly (`FALLBACK_HEURISTIC`) when `forecast-service` is unreachable.
- **Circuit Breakers & Resilience:** Resilience4j circuit breakers and retries for inter-service calls.

### Frontend (React + Vite)
- **Schedule Planning & Simulation:** Full-day timetable generation, manual trip proposals, and approval submission.
- **Fleet & Maintenance Management:** Train readiness status (`IN_SERVICE`, `STANDBY`, `IN_MAINTENANCE`), mileage balancing, and Certificate of Fitness (CoF) workflows.
- **Approver Panel:** Approval queue for schedule proposals, registration requests, and fleet overrides.
- **Alerts & Reports:** Operational alert drawer and fleet/schedule summary reports.

---

## ⚙️ Getting Started

### Prerequisites
- **Docker & Docker Compose** (Recommended)
- Or for local development: **Java OpenJDK 17+**, **Maven 3.8+**, **Python 3.11+**, **Node.js 20 LTS**, **MongoDB 7**, and **Oracle Free / XE**.

### Option 1: Docker Compose (Recommended)

1. Copy the environment template and set your secrets:
   ```bash
   cp .env.example .env
   ```
2. Start all services:
   ```bash
   docker compose up -d --build
   ```
3. Access the UI at `http://localhost:5173` (or `http://localhost:80`) and API Gateway at `http://localhost:8090`.

### Option 2: Running Individual Services Locally

- **Java services:**
  ```powershell
  cd schedule-service
  .\mvnw.cmd spring-boot:run
  ```
- **Forecast service:**
  ```powershell
  cd forecast-service
  pip install -r requirements.txt
  uvicorn app.main:app --host 0.0.0.0 --port 8002
  ```
- **Frontend:**
  ```powershell
  cd frontend
  npm install
  npm run dev
  ```
