# Dokit — Constant-Memory Asynchronous Document Processing Engine

![Java 21](https://img.shields.io/badge/Java-21-orange.svg)
![Spring Boot 4.1.2](https://img.shields.io/badge/Spring_Boot-4.1.2-brightgreen.svg)
![React](https://img.shields.io/badge/React-Vite-blue.svg)
![PostgreSQL 18](https://img.shields.io/badge/PostgreSQL-18-336791.svg)
![Docker](https://img.shields.io/badge/Docker-Multi--Stage-2496ED.svg)

**Live Demo:** [Insert Vercel URL Here] | **Backend API:** [Insert Render URL Here]

Dokit is a fault-tolerant, full-stack document processing engine built with Spring Boot, PostgreSQL, Apache Tika, and React. It decouples HTTP file ingestion from CPU- and I/O-intensive text extraction, using disk-backed streaming and bounded worker pools to ingest multi-gigabyte concurrent uploads inside a strict **512 MB JVM heap cap** with zero `OutOfMemoryError` crashes.

---

## Engineering Evolution: From MVP to Multi-GB Streaming

This project was built and stress-tested iteratively, solving real production bottlenecks at each stage rather than stopping at a basic CRUD prototype.

### Phase 1: Core Asynchronous MVP & Security Hardening
The initial build established a production-ready asynchronous ingestion pipeline deployed via multi-stage Docker containers (Render) and Vercel:
*   **Non-Blocking Request Path:** `POST /api/documents/upload` persists file metadata, writes the document, enqueues a `ProcessingJob`, and immediately returns `200 OK`—freeing Tomcat HTTP threads instead of blocking while Apache Tika parses documents.
*   **Bounded Worker Pool (`ThreadPoolTaskExecutor`):** Restricts concurrent background extraction to a fixed pool of worker threads with a bounded task queue, preventing unbounded thread creation under traffic spikes.
*   **Fault-Tolerant State Machine & Poison-Pill Protection:** Jobs transition strictly across `QUEUED` -> `PROCESSING` -> `COMPLETED` / `FAILED`. Failed jobs can be retried up to 3 attempts; any corrupted "poison-pill" file that exhausts retries locks permanently into `FATAL_ERROR` so it cannot infinitely burn CPU cycles.
*   **Tenant Isolation (IDOR Prevention) & Auth:** Every `Document` and `ProcessingJob` is bound to an unguessable `ownerId` UUID. Service-layer queries and retry endpoints strictly enforce ownership checks alongside Spring Security HTTP Basic auth and `BCryptPasswordEncoder` password hashing.

### Phase 2: Multi-File Concurrent Load Testing & Backpressure Validation
To verify that HTTP ingestion stayed responsive under burst traffic, a custom 20-thread Java `HttpClient` load generator (`benchmarks/DokitLoadBenchmark.java`) fired 150 rapid uploads across three workload profiles:
*   **Baseline (10.5 KB × 50 requests):** 100% success at **31.71 req/sec** (`519 ms` P50 latency).
*   **Heavy Payload Burst (2.08 MB × 50 requests, ~104 MB total):** Scaling payload size by **~200×** added only **39 ms** to median upload latency (`558 ms` P50, 100% success, **28.17 req/sec**), proving extraction was fully decoupled from HTTP request handling.
*   **Poison-Pill Saturation Burst (Corrupted PDFs × 50 requests):** Firing a 3rd consecutive burst after 100 in-flight jobs saturated the bounded queue. The pool intentionally shed 2 overflow requests via backpressure (`48/50` accepted, `96%`) instead of allowing the queue to grow unbounded and crash the JVM.

### Phase 3: The Multi-GB Bottleneck (Why RAM Buffering Breaks Concurrency)
Scaling the target workload to **multiple simultaneous 1 GB files** exposed a fundamental memory bottleneck in standard upload architectures:
1.  **Heap Exhaustion on Upload:** Buffering uploaded payloads in RAM scales linearly with concurrent users (3 simultaneous 1 GB uploads require 3 GB+ of heap before processing even begins).
2.  **Extraction Amplification:** Calling `tika.parseToString()` allocates a massive contiguous Java `String` in heap (often 2–3× the file size during parsing), immediately triggering `OutOfMemoryError` under multi-user load.
3.  **Database Bloat:** Storing gigabytes of raw extracted text inside a PostgreSQL row stalls JDBC/Hibernate serialization and spikes heap allocation.

### Phase 4: Disk-Backed Streaming Architecture (RAM -> Internal Storage)
To keep JVM heap consumption constant regardless of file size or concurrency, all three layers of the pipeline were refactored off JVM heap RAM onto disk-backed streaming:

| Pipeline Layer | Before (Heap-Bound / OOM Risk) | After (Constant-Memory Disk Streaming) |
| :--- | :--- | :--- |
| **1. Tomcat Ingestion** | Large payloads buffered in JVM memory | `file-size-threshold: 2MB` spills uploads directly to disk temp storage |
| **2. File Persistence** | Loading `byte[]` into heap memory | `MultipartFile.transferTo(Path)` moves/streams straight from disk temp to `uploads/` |
| **3. Apache Tika Extraction** | `tika.parseToString()` holds full text in RAM | `tika.parse(Path)` streams via an **8 KB `char[]` buffer** directly to `uploads/extracted/{docId}.txt` |
| **4. PostgreSQL Storage** | Full document text stored in DB column | Persists a fast **50,000-character preview** in PostgreSQL with disk pointer metadata |
| **5. Load Generator** | `Files.readAllBytes()` crashes test client at 1 GB | `DokitStreamingLoadBenchmark.java` streams from disk via `SequenceInputStream` + `BodyPublishers.ofInputStream()` |

---

## Performance & Evaluation Results

Evaluated locally against **Spring Boot 4.1.2**, **PostgreSQL 18**, and **Java 21/22** using custom multi-threaded Java `HttpClient` benchmarks, live JVM heap profiling (`jcmd GC.heap_info`), and an automated JUnit 5 + Mockito test suite.

### 1. Concurrent Load & Streaming Benchmarks

| Test Scenario | Payload Size | Concurrency | Success Rate | Throughput / Bandwidth | P50 Latency | P95 / P99 Latency |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **Baseline Text Upload** | 10.5 KB | 20 threads (50 reqs) | 100% (50/50) | 31.71 req/sec | 519 ms | 1,131 ms (P99) |
| **Heavy Payload Burst** | 2.08 MB (~104 MB total) | 20 threads (50 reqs) | 100% (50/50) | 28.17 req/sec | 558 ms | 1,159 ms (P95) |
| **Poison-Pill Saturation Burst** | 9 B (Corrupted PDF) | 20 threads (50 reqs) | 96% (48/50)* | 45.85 req/sec | 353 ms | 512 ms (P95) / 616 ms (P99) |
| **1 GB Streaming Stress Test** | 1.01 GB × 3 (2.96 GB total) | 3 simultaneous streams | 100% (3/3) | 30.02 MB/sec | 100.89 s | 100.89 s (Max) |

*\*2 requests were shed via bounded-queue backpressure after 148 rapid-fire jobs saturated the worker pool, preserving JVM stability.*

### 2. Constant-Memory JVM Heap Profile (`-Xmx512m`)

Measured via `jcmd DokitApplication GC.heap_info` while ingesting **3 simultaneous 1.01 GB uploads (3,029.30 MB / 2.96 GB total)** under a strict **512 MB max JVM heap** (`-Xmx512m`):

| Lifecycle Stage | Heap Cap (`-Xmx`) | Committed Heap | Used Heap | Engineering Takeaway |
| :--- | :--- | :--- | :--- | :--- |
| **Idle Baseline** | 512.0 MB | 67.0 MB (`68,608 KB`) | Minimal | Clean Spring Boot startup footprint |
| **Peak Under 2.96 GB Load** | 512.0 MB | 179.0 MB (`183,296 KB`) | **121.0 MB** (`123,889 KB`) | Used only **23.6%** of heap cap (~25× smaller than total in-flight data) |
| **Post-GC Settle** | 512.0 MB | 179.0 MB (`183,296 KB`) | **61.8 MB** (`63,292 KB`) | ~59 MB cleanly reclaimed; **zero memory leaks or OOM crashes** |

### 3. Automated Unit Test Suite
*   **JUnit 5 + Mockito (`./mvnw test`):** `6/6` service-layer unit tests passing (`DocumentServiceTest`, `JobServiceTest`) plus Spring context verification (`7/7` total), validating:
    *   UUID-based IDOR attack blocking when a non-owner attempts to retry another user's job.
    *   Poison-pill retry blocking once `attemptCount >= maxAttempts` (3).
    *   State-machine enforcement rejecting retries on `COMPLETED` jobs.
    *   Empty multipart file rejection and tenant-isolated document queries.

---

## Tech Stack

**Backend (Java / Spring Boot)**
*   **Core:** Java 21, Spring Boot 4.1.2, Spring Web, Spring Security
*   **Persistence:** PostgreSQL 18, Spring Data JPA, Hibernate
*   **Document Extraction:** Apache Tika (Streaming `Reader` API)
*   **Testing & Benchmarking:** JUnit 5, Mockito, Java `HttpClient`, `jcmd`
*   **Deployment:** Multi-stage Docker build on Render

**Frontend (React / Vite)**
*   **Core:** React, Vite, Custom Hooks
*   **Styling:** Tailwind CSS, Lucide React Icons
*   **Deployment:** Vercel

---

## Repository Structure

```text
├── dockit/                         # Spring Boot REST API & Async Workers
│   ├── src/
│   │   ├── main/java/com/dokit/backend/
│   │   │   ├── config/             # SecurityConfig, Async ThreadPool config
│   │   │   ├── controller/         # Auth, Document, and Job REST endpoints
│   │   │   ├── entity/             # User, Document, ProcessingJob JPA entities
│   │   │   ├── processor/          # Streaming Apache Tika @Async worker
│   │   │   ├── repository/         # Spring Data JPA repositories
│   │   │   └── service/            # Business logic, IDOR & retry guards
│   │   ├── main/resources/         # application.yml (disk-spill & env config)
│   │   └── test/java/              # JUnit 5 + Mockito unit test suites
│   ├── Dockerfile                  # Multi-stage Maven + JRE 21 build
│   ├── mvnw / mvnw.cmd             # Maven Wrapper scripts
│   └── pom.xml                     # Dependencies
├── frontend/                       # React + Vite SPA Dashboard
│   ├── src/                        # Components, views, API hooks
│   └── package.json
├── benchmarks/                     # Standalone Java 21 Load Test Runners
│   ├── DokitLoadBenchmark.java             # 20-thread burst & backpressure test
│   └── DokitStreamingLoadBenchmark.java    # Disk-streaming multi-GB load test
└── .gitignore                      # Global monorepo ignore rules
```

---

## Local Development & Benchmarking Setup

### Prerequisites
*   Java 21+ (JDK)
*   Node.js 18+
*   PostgreSQL 18 running locally on port `5432`

### 1. Database Setup
```sql
CREATE DATABASE dokit;
```

### 2. Run Backend & Unit Tests
```powershell
cd dockit
$env:DB_PASSWORD="your_local_postgres_password"

# Run automated JUnit 5 + Mockito test suite
.\mvnw.cmd test

# Start backend with a strict 512 MB heap cap
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.jvmArguments=-Xmx512m"
```
*API runs on `http://localhost:8080`.*

### 3. Run Frontend
```powershell
cd frontend
npm install
npm run dev
```
*Dashboard runs on `http://localhost:5173`.*

### 4. Reproducing the Load Benchmarks
From the repository root (with the backend running locally):
```powershell
# 20-thread concurrent burst test (50 uploads)
java benchmarks/DokitLoadBenchmark.java test-samples/large_sample.txt

# 3 simultaneous 1 GB disk-backed streaming uploads (requires max-file-size: 1100MB locally)
java benchmarks/DokitStreamingLoadBenchmark.java test-samples/huge_1gb.txt 3

# Live JVM heap inspection
jcmd DokitApplication GC.heap_info
```

---

## Environment Variables (Production)

> **Production Guardrail:** While the streaming pipeline is verified up to multi-GB uploads locally, production `application.yml` enforces a `50MB` `max-file-size` limit alongside `file-size-threshold: 2MB` to protect free-tier ephemeral container disk space.

**Backend (Render)**
*   `PORT`: Container bind port (Render injects automatically)
*   `DB_URL`: PostgreSQL JDBC URL (`jdbc:postgresql://<host>/<dbname>`)
*   `DB_USERNAME`: Database username
*   `DB_PASSWORD`: Database password
*   `FRONTEND_URL`: Allowed CORS origin (e.g., `https://dokit.vercel.app`)

**Frontend (Vercel)**
*   `VITE_API_BASE_URL`: Live backend API base URL (e.g., `https://dokit-backend.onrender.com/api`)

---

## Future Roadmap

*   **Object Storage Offloading (S3 / Cloudflare R2):** Replace local ephemeral container disk with pre-signed direct-to-S3 multipart uploads and streamed worker downloads for horizontal multi-instance scaling.
*   **Distributed Message Broker:** Swap the in-JVM `ThreadPoolTaskExecutor` queue for Redis Streams or RabbitMQ so queued jobs survive container restarts and scale across independent worker replicas.
*   **AI Structured Data Extraction:** Pipe streamed text output into LLM structured-output endpoints to convert invoices, resumes, and contracts into typed JSON schemas.
*   **Per-Tenant Rate Limiting & Quotas:** Add Redis-backed token-bucket rate limiting and monthly storage/extraction quotas per user tier.