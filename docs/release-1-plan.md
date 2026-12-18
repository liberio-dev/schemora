# Schemora Release 1: Plan

> **Status 2026-12-06:** F2 (table ownership) moved out of Release 1 (decision S3). F1, Spring Boot starters, samples and release preparation are built. Remaining: F3 rollback decision, Maven Central namespace verification and the actual publish.

What we are solving, the building blocks we need, and the order we build them in.
This is a **plan**, not the design: items marked *(decision)* are settled one by one with Tabish and recorded in [decisions.md](decisions.md).

---

## 1. What we are solving

| Goal | Problems solved | Proven by (acceptance criteria) |
|---|---|---|
| **G1: Service-aware history.** Many services migrate one database with no shared version numbers, and no service is blocked by another's migrations. | P1 version collisions, P2 validation failures, P3 concurrent startup (minimum), P7 single view (partly) | A1, A2, A3, A4, A5, A6 |
| **G2: Table ownership.** Services declare tables they own; changes to someone else's table are blocked unless deliberately allowed, and every allowed change is recorded. | P5 no ownership (and groundwork for P6) | A7, A8, A9, A10 |
| **Platform.** Works on Java 8 + Boot 2.x and Java 17+ + Boot 3.x; published to Maven Central. | | A11, A12 |

Not in Release 1: cross-service dependencies, breaking-change detection, failure recovery across services, drift detection, heavy-migration safety, undo, build-time checks.

---

## 2. Building blocks

### In `schemora-core` (plain Java 8 + JDBC, the real engine)

| # | Block | What it does | Serves |
|---|---|---|---|
| C1 | **Migration loader** | Finds the service's migration files (e.g. `V5__add_col.sql`), reads them, computes checksums, orders them by local version. | A1 |
| C2 | **History store** | The single shared history table: one row per (service, migration) with time, checksum, outcome. Creates the table if missing. | A1, A2, A6 |
| C3 | **Lock** | Makes sure only one pod migrates at a time, and that a killed pod never leaves a stuck lock. | A5 |
| C4 | **Executor** | Compares "what this service has" with "what history says this service applied", runs the pending ones in order, and records each result. Looks only at its own service's rows. | A1, A2, A4 |
| C5 | **Flyway importer** | On first run, copies the service's rows from an existing `flyway_schema_history` so nothing runs twice. | A3 |
| C6 | **Ownership registry** | The shared table of "service X owns table T", plus grants. Registers claims at startup and detects conflicting claims. | A10 |
| C7 | **SQL analyser** | Reads each migration's SQL and works out which tables its DDL changes (`ALTER TABLE orders ...` → `orders`). | A7 |
| C8 | **Ownership enforcer** | Before a migration runs: are all tables it changes owned by this service, unclaimed, or explicitly allowed? Applies off / warn / strict, and records cross-service changes. | A7, A8, A9 |
| C9 | **Database dialect** | The small database-specific parts: lock SQL, DDL-in-transaction behaviour, table-name case rules. PostgreSQL first. | A11 |
| C10 | **Public API** | One small entry point that frameworks (or plain Java users) call: configure, then `migrate()`. This is the API users and adapters see, so it must stay stable. | all |

### In each Spring Boot adapter (thin, about 3–5 classes)

| # | Block | What it does |
|---|---|---|
| S1 | **Properties** | Binds `schemora.*` from `application.yml` into the core's configuration. |
| S2 | **Auto-configuration** | Creates and runs Schemora on startup, using the app's `DataSource`. |
| S3 | **Startup ordering** | Makes sure migrations finish before JPA/Hibernate and the rest of the app use the database. |
| S4 | **Flyway handling** | Turns off Spring Boot's own Flyway auto-configuration for the same database, with a warning. |
| S5 | **Registration file** | `spring.factories` (Boot 2) / `AutoConfiguration.imports` (Boot 3), so Spring finds S2. |

---

## 3. What happens when a service starts (high level)

```
app starts
  └─ adapter reads schemora.* config, gets the DataSource
      └─ core:
          1. create history + registry tables if missing
          2. take the database lock (wait if another pod holds it)
          3. first run only: import this service's Flyway history
          4. register / verify this service's table claims    → conflict = clear error
          5. load local migrations, compare with this service's history rows
          6. for each pending migration, in order:
               a. analyse SQL → which tables it changes
               b. check ownership (off / warn / strict, allowed cross-service?)
               c. run it, record the result (and any cross-service change)
          7. release the lock
  └─ app continues startup (JPA, web, ...)
```

Migrations of other services are never loaded or validated. They are simply rows in the history that this service ignores.

---

## 4. Milestones (build order)

Each milestone ends with something you can run and check.

| M | Milestone | Output | How to check |
|---|---|---|---|
| M0 | Project skeleton | 5 modules, build rules, GitHub repo | `mvn install` succeeds, **done** |
| M1 | **Solution design** | Answers to Q1–Q16, table structures, config format, public API, package layout → `docs/design.md` | You approve the document |
| M2 | Migration loader (C1) | Reads and orders migration files, checksums | Unit tests, no database needed: **done** |
| M3 | History + executor on PostgreSQL (C2, C4, C9, C10) | Two services with their own `V5` in one database | Integration tests with real PostgreSQL in Docker (Testcontainers): A1, A2, A6: **done** (also A4) |
| M4 | Locking (C3) | Many concurrent "pods" apply each migration once | Concurrency test: A5: **done** (advisory lock; killed-pod test) |
| M5 | Flyway import (C5) | A Flyway service switches without re-running anything | Test against a real Flyway-made history: A3: **done** (H2, PostgreSQL, MySQL, Boot samples) |
| M6 | Ownership registry (C6) | Claims stored; duplicate claim gives clear error | Tests: A10: *moved out of R1 (S3)* |
| M7 | SQL analysis + enforcement (C7, C8) | Cross-service change blocked / warned / allowed + recorded | Tests: A7, A8, A9: *moved out of R1 (S3)* |
| M8 | Boot 2 adapter + sample app (S1–S5) | Sample app on a real **Java 8** JDK migrates on startup | Run sample: A11 (part 1), A4: **done** (tests and fat JAR on Java 8) |
| M9 | Boot 3 adapter + sample app | Sample app on Java 17/21 | Run sample: A11 (part 2): **done** (tests and fat JAR on Java 21; Java 17 in CI) |
| M10 | Second database (MySQL) *(decision: in or after R1?)* | Same tests pass on MySQL: **done** (MySQL 8.4, MariaDB 11.4) | Test suite on MySQL |
| M10b | SQL Server (V25–V27) | Same tests pass on SQL Server: **done** (SQL Server 2022, Java 8 and 21) | `SchemoraSqlServerTest` |
| M11 | Release preparation | README, LICENSE, `<scm>`, sources/javadoc jars, signing, CI on Java 8/17/21, publish to Central | Artifacts visible on Maven Central: A12: *prepared* (README, LICENSE, POM metadata, release profile, CI); publish pending |

The core (M2–M7) is built and fully tested **before** any Spring code. That keeps the engine independent of Spring and means the adapters stay thin.

---

## 5. Decisions needed, and when

| Needed before | Decisions |
|---|---|
| M1 design (now) | Q13 cross-service model (most important) · Q8 registry table (D8) · D7 own executor vs. Flyway · Q1/Q2 Flyway compatibility and import · Q3/Q4 ordering and uniqueness · Q6 lock · Q7 databases · Q9–Q12, Q14–Q16 ownership rules · public API and config property names · table names and columns |
| M7 | How SQL is analysed (see risk R1) |
| M11 | Repo public, CI provider, signing key setup |

---

## 6. Risks to keep in view

| ID | Risk | Why it matters | Early idea |
|---|---|---|---|
| R1 | **SQL analysis** is the hardest part. | Real migrations contain comments, quoted names, schemas (`public.orders`), procedures, dynamic SQL. A full SQL parser library is a heavy dependency (and newer versions need Java 11+). | Decide in M1: small own DDL scanner covering common statements, vs. a parser library pinned to a Java 8 version. Unrecognised SQL follows Q15. |
| R2 | **Locks and DDL behave differently per database.** | PostgreSQL can roll back DDL; MySQL commits it immediately, so a failed migration can be half-applied. | Keep these differences in the dialect (C9); start with PostgreSQL. |
| R3 | **Public API is permanent once published.** | Users' code and config depend on names. | Agree names in M1; keep the public surface small. |
| R4 | **Startup ordering in Spring.** | If JPA starts before migrations, apps fail randomly. | Copy the proven pattern Spring Boot uses for Flyway. |
