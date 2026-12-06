# Schemora: What Is Built and How It Works

A walkthrough of everything built so far in `schemora-core` (F1: service-aware DB versioning), with flowcharts,
sample code, the real messages users see, and every command needed to build, test and try it.

> **About the examples.** They use a mutual-fund investment platform in the style of FundsIndia: several services
> (KYC, SIP, orders, portfolio, payments, NAV) sharing one PostgreSQL database. Service and table names are
> **illustrative**, not a real production schema.

**Status:** core engine built and tested (43 tests, on Java 8 and Java 21, H2 and real PostgreSQL).
Not built yet: Flyway import, baseline, MySQL, repair command, Spring Boot starters, F2 permissions, F3 rollback.

---

## Contents

1. [The problem, in fintech terms](#1-the-problem-in-fintech-terms)
2. [The idea in one picture](#2-the-idea-in-one-picture)
3. [The example platform](#3-the-example-platform)
4. [Project structure](#4-project-structure)
5. [How a service starts: end-to-end flow](#5-how-a-service-starts-end-to-end-flow)
6. [How Schemora decides what to run](#6-how-schemora-decides-what-to-run)
7. [Many pods at once: the lock](#7-many-pods-at-once-the-lock)
8. [When a migration fails](#8-when-a-migration-fails)
9. [The history table](#9-the-history-table)
10. [Sample code](#10-sample-code)
11. [What users see: real log and error messages](#11-what-users-see-real-log-and-error-messages)
12. [Classes and what each one does](#12-classes-and-what-each-one-does)
13. [Tests: what is proven](#13-tests-what-is-proven)
14. [Commands: end to end](#14-commands-end-to-end)
15. [Not built yet](#15-not-built-yet)

---

## 1. The problem, in fintech terms

An investment platform often grows from one application into many services, while still sharing **one database**
(`investments`): the KYC team, the SIP team and the orders team all deploy on their own schedule, but against the
same PostgreSQL.

With Flyway, all of them write into **one** `flyway_schema_history` that has no idea which service a row belongs to:

| What happens | Effect on the platform |
|---|---|
| SIP team ships `V5__add_step_up.sql`, orders team ships `V5__add_folio_number.sql` | **Version collision.** Flyway sees two V5s. Teams start reserving version numbers in a spreadsheet. |
| `order-service` restarts and finds SIP's V5 in the history, which it doesn't have locally | **Refuses to start.** The SIP team's deploy just broke order placement. |
| 6 pods of 4 services restart together after a node rotation | **Race to migrate.** A pod killed mid-migration leaves a lock behind; nobody starts until someone deletes it by hand. |
| On-call at 9:15 AM market open: "who changed `mf_orders` last night?" | **No answer** without digging through four repos. |

## 2. The idea in one picture

> **One shared history table, but every row is stamped with the service that owns it.
> Each service reads and validates only its own rows.**

```mermaid
flowchart LR
    subgraph DB["Shared PostgreSQL: investments"]
        H[("schemora_history<br/>sip-service V1, V5<br/>order-service V1, V5<br/>kyc-service V1..V12")]
        T1[(sip_mandates)]
        T2[(mf_orders)]
        T3[(kyc_records)]
    end
    S1[sip-service] -->|reads only<br/>sip-service rows| H
    S2[order-service] -->|reads only<br/>order-service rows| H
    S3[kyc-service] -->|reads only<br/>kyc-service rows| H
```

A migration's identity is **(service name, version)**. `(sip-service, 5)` and `(order-service, 5)` are different
rows, so collisions are impossible, and a service never even looks at another service's rows.

The same design works unchanged when a service has its **own** database: the history table then simply contains
one service name.

## 3. The example platform

| Service | Owns tables (illustrative) | Example migrations |
|---|---|---|
| `kyc-service` | `investors`, `kyc_records`, `nominees` | `V1__create_investors.sql`, `V7__add_ckyc_number.sql` |
| `sip-service` | `sip_mandates`, `sip_instalments` | `V1__create_sip_mandates.sql`, `V5__add_step_up.sql` |
| `order-service` | `mf_orders`, `order_status_log` | `V1__create_mf_orders.sql`, `V5__add_folio_number.sql` |
| `portfolio-service` | `holdings`, `capital_gains` | `V1__create_holdings.sql` |
| `payment-service` | `payments`, `bank_mandates` | `V1__create_payments.sql` |
| `nav-service` | `nav_history`, `schemes` | `V1__create_schemes.sql`, `R__latest_nav_view.sql` |

Database layouts Schemora supports (all with the same code and settings):

```mermaid
flowchart TB
    subgraph T1["T1: own database"]
        P1[payment-service] --> D1[(payments DB<br/>history: payment-service)]
    end
    subgraph T2["T2: shared database"]
        K[kyc-service] --> D2[(investments DB<br/>history: kyc, sip, order)]
        S[sip-service] --> D2
        O[order-service] --> D2
    end
    subgraph T3["T3: shared DB, schema per service"]
        PF[portfolio-service] --> D3[(schema portfolio<br/>schema nav<br/>schema schemora: history)]
        N[nav-service] --> D3
    end
    subgraph T4["T4: one service, two databases"]
        O2[order-service] --> D4[(orders DB)]
        O2 --> D5[(shared reporting DB)]
    end
```

## 4. Project structure

```
schemora/
├── pom.xml                                parent: dev.liberio:schemora-parent:0.1.0-SNAPSHOT
├── docs/                                  plan, decisions, designs, this file
├── schemora-core/                         THE ENGINE: Java 8, plain JDBC, zero runtime dependencies
│   └── src/main/java/dev/liberio/schemora/
│       ├── Schemora.java                  public entry point (builder, migrate(), history())
│       ├── MigrateResult.java             public: what migrate() did
│       ├── HistoryEntry.java              public: one history row
│       ├── Mode.java                      public: MIGRATE / VALIDATE
│       ├── SchemoraException.java         public: every failure, with an actionable message
│       └── internal/                      not for users; may change any time
│           ├── resolve/                   finding and reading migration files
│           ├── sql/                       splitting files into statements
│           ├── db/                        PostgreSQL / H2 specifics, lock, history table
│           ├── engine/                    deciding what to run, running it
│           └── util/                      host (pod) name
├── schemora-spring-boot2-autoconfigure/   empty for now (Spring Boot 2, Java 8)
├── schemora-spring-boot2-starter/         empty for now
├── schemora-spring-boot3-autoconfigure/   empty for now (Spring Boot 3, Java 17)
└── schemora-spring-boot3-starter/         empty for now
```

```mermaid
flowchart BT
    core["schemora-core<br/>Java 8 · no Spring"]
    a2["boot2-autoconfigure<br/>Java 8"] --> core
    a3["boot3-autoconfigure<br/>Java 17"] --> core
    s2["boot2-starter"] --> a2
    s3["boot3-starter"] --> a3
    app2["Your service<br/>Spring Boot 2.x, Java 8+"] --> s2
    app3["Your service<br/>Spring Boot 3.x, Java 17+"] --> s3
    style core fill:#d4edda
    style a2 fill:#eee
    style a3 fill:#eee
    style s2 fill:#eee
    style s3 fill:#eee
```
Green = built. Grey = next steps.

## 5. How a service starts: end-to-end flow

What happens inside `Schemora.migrate()` when, say, `sip-service` starts:

```mermaid
flowchart TD
    A([sip-service calls migrate]) --> B[Read migration files<br/>from db/migration]
    B --> B1{File names valid?<br/>Versions unique<br/>within sip-service?}
    B1 -- no --> X1[/SchemoraException:<br/>bad name or duplicate V5/]
    B1 -- yes --> C[Open ONE database connection]
    C --> D[Detect database:<br/>PostgreSQL or H2]
    D --> M{mode?}
    M -- VALIDATE --> V[Read sip-service rows<br/>change nothing, no lock] --> V1{Anything pending?}
    V1 -- yes --> X2[/SchemoraException:<br/>N migrations not applied/]
    V1 -- no --> OK
    M -- MIGRATE --> E[Take migration lock<br/>wait if another pod holds it]
    E --> F[Create schemora_history<br/>if it does not exist]
    F --> G[Read ONLY sip-service rows]
    G --> H[Planner: compare local files<br/>with sip-service rows]
    H --> H1{Problems?<br/>edited file, FAILED row,<br/>out of order}
    H1 -- yes --> X3[/SchemoraException:<br/>only sip-service blocked/]
    H1 -- no --> I[For each pending migration, in order]
    I --> J[Split file into statements<br/>run them, write history row]
    J --> I
    I -- all done --> K[Release lock]
    K --> OK([MigrateResult:<br/>applied list + current version])
    X3 --> K2[Release lock]
```

Key points:
- Files are read and checked **before** connecting, so a typo fails fast.
- Rows of other services are **never read** during a migration. They cannot break this service.
- The lock is always released (`finally`), and if the pod dies, PostgreSQL releases it anyway (section 7).

## 6. How Schemora decides what to run

The planner (`MigrationPlanner`) looks at every local file and every own history row:

```mermaid
flowchart TD
    S([For each versioned file / own row]) --> A{Own row is FAILED?}
    A -- yes --> E1[ERROR: fix DB, delete FAILED row]
    A -- no --> B{Row exists for this version?}
    B -- "yes, file exists" --> C{Checksum equal?}
    C -- yes --> SKIP[Already applied: skip]
    C -- no --> E2[ERROR: applied file was edited]
    B -- "row exists, NO file" --> D{Version higher than<br/>newest local file?}
    D -- yes --> FUT[Rolling deploy: newer pod<br/>already applied it. OK]
    D -- no --> W[WARNING: file deleted]
    B -- "file exists, NO row" --> F{Lower than newest<br/>applied version?}
    F -- no --> RUN[PENDING: run it]
    F -- yes --> G{outOfOrder enabled?}
    G -- yes --> RUN
    G -- no --> E3[ERROR: give it a higher version]
```

Repeatable files (`R__latest_nav_view.sql`) run after all versioned ones, and run again **whenever their content
changes** (checksum differs from the last time they ran).

All errors are collected and reported **together**, so a developer can fix everything in one go. Every error message
says `(other services are not affected)`.

### Example: rolling deployment of `order-service`

```mermaid
sequenceDiagram
    participant New as order-service pod (new build, has V1..V6)
    participant Old as order-service pod (old build, has V1..V5)
    participant DB as schemora_history
    New->>DB: applies V6, writes (order-service, 6)
    Old->>DB: restarts, reads order-service rows: V1..V6
    Note over Old: V6 unknown locally but NEWER than my files<br/>= applied by a newer pod. Accept.
    Old-->>Old: starts normally
```
Flyway fails here by default; Schemora doesn't, so rolling deploys don't crash-loop.

## 7. Many pods at once: the lock

At market open, a deploy restarts 5 pods each of `kyc-service`, `sip-service` and `order-service`: 15 pods
call `migrate()` at the same moment.

```mermaid
sequenceDiagram
    participant K as kyc pod 1
    participant S as sip pod 3
    participant O as order pod 2
    participant PG as PostgreSQL
    K->>PG: pg_try_advisory_lock(key)
    PG-->>K: true (lock granted)
    S->>PG: pg_try_advisory_lock(key)
    PG-->>S: false
    O->>PG: pg_try_advisory_lock(key)
    PG-->>O: false
    Note over S,O: retry every 0.5 s,<br/>log holder every 30 s
    K->>PG: run kyc migrations, write rows
    K->>PG: pg_advisory_unlock(key)
    S->>PG: pg_try_advisory_lock(key)
    PG-->>S: true
    S->>PG: run sip migrations
    S->>PG: unlock
```

**Why an advisory lock?** It belongs to the database *connection*. If `kyc pod 1` is killed (OOM, node drained)
in the middle, its connection drops and **PostgreSQL frees the lock on its own**. There is no lock row that can get
stuck, so no 2 AM manual cleanup.

```mermaid
sequenceDiagram
    participant K as kyc pod 1
    participant S as sip pod 3
    participant PG as PostgreSQL
    K->>PG: lock granted
    S->>PG: try lock: false (waiting...)
    Note over K: pod killed (OOMKilled)
    K--xPG: connection gone
    PG->>PG: session ends, lock freed automatically
    S->>PG: try lock: true
    S->>PG: migrates normally
```

Two more safety nets:
- **One lock per history table** (i.e. per database): services migrate one after another, so two services never
  alter tables at the same instant.
- The table has a **unique (service_name, version)** constraint: even a bug could not record a migration twice.

Known limit: PgBouncer in *transaction* pooling mode breaks session locks. Point Schemora at a direct connection.

## 8. When a migration fails

```mermaid
flowchart TD
    A[Run migration] --> B{Database can roll back<br/>schema changes?}
    B -- "PostgreSQL: yes" --> C[All statements + history row<br/>in ONE transaction]
    C --> D{Error?}
    D -- no --> E[COMMIT: changes + SUCCESS row together]
    D -- yes --> F[ROLLBACK: nothing changed,<br/>NO history row]
    F --> G[Fix the file, restart: retried automatically]
    B -- "H2 / MySQL: no" --> H[Statements commit one by one]
    H --> I{Error?}
    I -- no --> J[Write SUCCESS row]
    I -- yes --> K[Write FAILED row]
    K --> L[Only THIS service blocked until<br/>DB checked and FAILED row removed]
```

Exception on PostgreSQL: statements that cannot run in a transaction (`CREATE INDEX CONCURRENTLY`, `VACUUM`, ...)
are detected and their migration runs without one, which is common for large tables like `nav_history`.

## 9. The history table

Created automatically on first run:

```sql
CREATE TABLE IF NOT EXISTS schemora_history (
  id               BIGINT GENERATED BY DEFAULT AS IDENTITY,  -- database-wide order of events
  service_name     VARCHAR(100)  NOT NULL,                   -- who owns this migration
  version          VARCHAR(50),                              -- local version; NULL = repeatable
  description      VARCHAR(200)  NOT NULL,                   -- from file name
  type             VARCHAR(20)   NOT NULL,                   -- SQL
  script           VARCHAR(1000) NOT NULL,                   -- file name
  checksum         INTEGER,                                  -- same algorithm as Flyway
  status           VARCHAR(20)   NOT NULL,                   -- SUCCESS / FAILED
  installed_by     VARCHAR(100),                             -- DB user
  installed_on     TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL,  -- DB clock
  execution_ms     INTEGER,
  host             VARCHAR(255),                             -- pod name
  schemora_version VARCHAR(20),                              -- library version that wrote it
  CONSTRAINT schemora_history_pk PRIMARY KEY (id),
  CONSTRAINT schemora_history_service_version_uk UNIQUE (service_name, version)
);
```

What the DBA / on-call sees (real output from the demo in section 14, plus illustrative extra rows):

```
investments=# SELECT id, service_name, version, script, status, installed_on, host
              FROM schemora_history ORDER BY id;

 id | service_name  | version | script                      | status  | installed_on        | host
----+---------------+---------+-----------------------------+---------+---------------------+---------------
  1 | sip-service   | 1       | V1__create_sip_mandates.sql | SUCCESS | 2026-12-02 09:01:12 | sip-6d9f-x2k
  2 | sip-service   | 5       | V5__add_step_up.sql         | SUCCESS | 2026-12-02 09:01:12 | sip-6d9f-x2k
  3 | order-service | 1       | V1__create_mf_orders.sql    | SUCCESS | 2026-12-02 09:03:40 | order-7c4b-p9q
  4 | order-service | 5       | V5__add_folio_number.sql    | SUCCESS | 2026-12-02 09:03:40 | order-7c4b-p9q
  5 | nav-service   |         | R__latest_nav_view.sql      | SUCCESS | 2026-12-02 09:05:02 | nav-58aa-t1m
```

Useful queries:

```sql
-- Who changed the schema in the last 24 hours?
SELECT service_name, script, installed_on, host FROM schemora_history
WHERE installed_on > now() - interval '1 day' ORDER BY id;

-- Current version of every service
SELECT service_name, max(string_to_array(version, '.')::int[]) AS current_version
FROM schemora_history WHERE status = 'SUCCESS' AND version IS NOT NULL GROUP BY service_name;

-- Anything failed?
SELECT * FROM schemora_history WHERE status = 'FAILED';
```

## 10. Sample code

### 10.1 Migration files (same format as Flyway)

```
sip-service/src/main/resources/db/migration/
├── V1__create_sip_mandates.sql
├── V5__add_step_up.sql
└── R__active_sips_view.sql

order-service/src/main/resources/db/migration/
├── V1__create_mf_orders.sql
└── V5__add_folio_number.sql            <- also V5: no conflict with sip-service
```

```sql
-- sip-service: V1__create_sip_mandates.sql
CREATE TABLE sip_mandates (
  id          BIGSERIAL PRIMARY KEY,
  investor_id BIGINT        NOT NULL,
  scheme_code VARCHAR(20)   NOT NULL,
  amount      NUMERIC(12,2) NOT NULL,
  sip_day     SMALLINT      NOT NULL CHECK (sip_day BETWEEN 1 AND 28),
  status      VARCHAR(20)   NOT NULL DEFAULT 'ACTIVE'
);
```

```sql
-- sip-service: V5__add_step_up.sql   (annual SIP step-up)
ALTER TABLE sip_mandates ADD COLUMN step_up_percent NUMERIC(5,2) DEFAULT 0;
```

```sql
-- sip-service: R__active_sips_view.sql   (re-runs whenever edited)
CREATE OR REPLACE VIEW active_sips AS
SELECT investor_id, scheme_code, amount, sip_day
FROM sip_mandates WHERE status = 'ACTIVE';
```

```sql
-- order-service: V1__create_mf_orders.sql
CREATE TABLE mf_orders (
  id          BIGSERIAL PRIMARY KEY,
  investor_id BIGINT        NOT NULL,
  scheme_code VARCHAR(20)   NOT NULL,
  order_type  VARCHAR(10)   NOT NULL,  -- PURCHASE / REDEMPTION / SWITCH
  amount      NUMERIC(14,2),
  units       NUMERIC(18,4),
  created_at  TIMESTAMPTZ   NOT NULL DEFAULT now()
);
```

```sql
-- order-service: V5__add_folio_number.sql
ALTER TABLE mf_orders ADD COLUMN folio_number VARCHAR(30);
```

PostgreSQL features the splitter handles correctly (semicolons inside the function body, a concurrent index on a
big table):

```sql
-- nav-service: V3__nav_audit_trigger.sql
CREATE FUNCTION touch_nav() RETURNS trigger AS $$
BEGIN
  NEW.updated_at := now();
  RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER nav_touch BEFORE UPDATE ON nav_history
  FOR EACH ROW EXECUTE FUNCTION touch_nav();
```

```sql
-- nav-service: V4__index_nav_date.sql   (runs outside a transaction automatically)
CREATE INDEX CONCURRENTLY nav_history_date_idx ON nav_history (scheme_code, nav_date);
```

### 10.2 Using it from Java (works today)

```java
import dev.liberio.schemora.HistoryEntry;
import dev.liberio.schemora.MigrateResult;
import dev.liberio.schemora.Schemora;

DataSource investmentsDb = ...; // HikariCP, PGSimpleDataSource, ...

// at startup of sip-service
MigrateResult result = Schemora.builder()
        .dataSource(investmentsDb)
        .serviceName("sip-service")          // required, permanent identity
        .build()                              // locations default: classpath:db/migration
        .migrate();

result.getAppliedMigrations();  // [V1__create_sip_mandates.sql, V5__add_step_up.sql]
result.getCurrentVersion();     // "5"
```

All options:

```java
Schemora schemora = Schemora.builder()
        .dataSource(investmentsDb)
        .serviceName("order-service")
        .locations("classpath:db/migration")          // or "filesystem:/opt/migrations"
        .historySchema("schemora")                    // same in every service (default: current schema)
        .historyTable("schemora_history")             // same in every service (this is the default)
        .mode(Mode.MIGRATE)                           // or Mode.VALIDATE: check only, change nothing
        .outOfOrder(false)                            // allow a hotfix V5.1 after V6?
        .lockTimeout(Duration.ofMinutes(10))          // wait for another pod
        .build();
```

Database-wide view (every service):

```java
for (HistoryEntry e : schemora.history()) {
    System.out.printf("%-15s V%-4s %-30s %-7s %s %s%n",
            e.getServiceName(), e.getVersion(), e.getScript(),
            e.getStatus(), e.getInstalledOn(), e.getHost());
}
```

`order-service` with its own DB **and** the shared reporting DB (layout T4): one instance per database.

```java
Schemora.builder().dataSource(ordersDb).serviceName("order-service")
        .locations("classpath:db/orders").build().migrate();

Schemora.builder().dataSource(reportingDb).serviceName("order-service")
        .locations("classpath:db/reporting").build().migrate();
```

A production deployment where only the DBA may change the schema: the service only checks.

```java
Schemora.builder().dataSource(investmentsDb).serviceName("kyc-service")
        .mode(Mode.VALIDATE).build().migrate();   // fails startup if anything is pending
```

### 10.3 With Spring Boot (planned, not built yet)

```xml
<dependency>
    <groupId>dev.liberio</groupId>
    <artifactId>schemora-spring-boot3-starter</artifactId>
    <version>0.1.0</version>
</dependency>
```

```yaml
schemora:
  service-name: sip-service   # property names not final
```
No Java code needed: it will run automatically before JPA starts.

## 11. What users see: real log and error messages

All messages below were produced by the real code (paths shortened).

**Normal start**
```
INFO: Schemora: service 'order-service' has 2 pending migration(s) on PostgreSQL.
INFO: Schemora: applied V1__create_mf_orders.sql (7 ms)
INFO: Schemora: applied V5__add_folio_number.sql (2 ms)
INFO: Schemora: service 'order-service' applied 2 migration(s), now at version 5.
```

**Restart, nothing to do**
```
INFO: Schemora: service 'sip-service' is up to date at version 5.
```

**Someone edited an already-applied file**
```
dev.liberio.schemora.SchemoraException: Service 'sip-service' cannot migrate (other services are not affected):
  - classpath:db/migration/V1__create_sip_mandates.sql was changed after it was applied on
    2026-12-02T16:29:39Z (checksum -63718831 in history, 1174578666 now). Applied migrations must not be
    edited: revert the change and put it in a new migration.
```

**A migration fails on PostgreSQL (typo `mf_ordrs`)**
```
dev.liberio.schemora.SchemoraException: Migration classpath:db/migration/V6__add_exit_load.sql of service
'order-service' failed at statement #2 of 2:
    ALTER TABLE mf_ordrs ADD COLUMN exit_load NUMERIC(5,2)
  Error: ERROR: relation "mf_ordrs" does not exist (SQL state 42P01)
All changes of this migration were rolled back. Fix the file and restart.
```
(The `redemption_audit` table created by statement #1 was rolled back too.)

**Hotfix with a lower version than already applied**
```
Service 'order-service' cannot migrate (other services are not affected):
  - classpath:db/migration/V5_1__fix_units_precision.sql has version 5.1, lower than already-applied V6
    of service 'order-service'. Give it a higher version, or enable out-of-order migrations for this service.
```

**Two files with the same version in one service**
```
Duplicate migrations within this service:
  - version 5 is used twice: classpath:db/migration/V5__add_step_up.sql and
    classpath:db/migration/V5__add_pause_flag.sql
Versions only need to be unique within one service; rename one of the files.
```

**Typo in a file name** (would otherwise be silently skipped)
```
Invalid migration file name 'V6_add_exit_load.sql': missing '__' between version and description,
e.g. V5__add_status.sql
```

**Missing configuration**
```
Invalid Schemora configuration:
  - serviceName is required (for example the value of spring.application.name)
```

**Waiting for another pod**
```
INFO: Schemora: waiting for the migration lock held by database session pid 4182
      (application 'PostgreSQL JDBC Driver') from 10.42.3.17, connected since 2026-12-02 09:15:02 ...
```

## 12. Classes and what each one does

```mermaid
classDiagram
    direction LR
    class Schemora {
      +builder() Builder
      +migrate() MigrateResult
      +history() List~HistoryEntry~
    }
    class MigrationResolver { +resolve(locations) }
    class ResourceScanner { +scan(location) }
    class MigrationFileName { +parse(name) }
    class ChecksumCalculator { +calculate(sql) int }
    class SqlStatementSplitter { +split(sql) List }
    class Dialects { +detect(conn) Dialect }
    class Dialect { <<interface>> }
    class PostgresDialect
    class H2Dialect
    class HistoryTable { +ensureExists() +findByService() +findAll() +insert() }
    class MigrationPlanner { +plan(files, ownRows) }
    class MigrationExecutor { +apply(migration) }
    Schemora --> MigrationResolver : 1 read files
    MigrationResolver --> ResourceScanner
    MigrationResolver --> MigrationFileName
    MigrationResolver --> ChecksumCalculator
    Schemora --> Dialects : 2 detect DB
    Dialects --> PostgresDialect
    Dialects --> H2Dialect
    PostgresDialect ..|> Dialect
    H2Dialect ..|> Dialect
    Schemora --> HistoryTable : 3 read own rows
    Schemora --> MigrationPlanner : 4 decide
    Schemora --> MigrationExecutor : 5 run
    MigrationExecutor --> SqlStatementSplitter
    MigrationExecutor --> HistoryTable
```

| Class | Package | Job |
|---|---|---|
| `Schemora` | public | Entry point. Builder validates config; `migrate()` runs the flow of section 5; `history()` lists all services. |
| `MigrateResult`, `HistoryEntry`, `Mode`, `SchemoraException` | public | What users get back / pass in. |
| `ResourceScanner` | `internal.resolve` | Finds `.sql` files in folders, in JARs, in Spring Boot fat JARs, or on disk (`filesystem:`). |
| `MigrationFileName` | `internal.resolve` | Parses `V5_1__add_x.sql` → version 5.1, description "add x". Rejects malformed `V` names. |
| `MigrationVersion` | `internal.resolve` | Orders versions like Flyway: 1 < 1.1 < 2 < 10. |
| `ChecksumCalculator` | `internal.resolve` | CRC32 exactly like Flyway (proven by a test against real Flyway). |
| `MigrationResolver` | `internal.resolve` | Combines the above; rejects duplicate versions within the service. |
| `SqlStatementSplitter` | `internal.sql` | Splits a file at `;` but not inside strings, comments or `$$` function bodies. |
| `Dialect` / `PostgresDialect` / `H2Dialect` | `internal.db` | Database specifics: lock, transactional DDL, table DDL. |
| `HistoryTable` | `internal.db` | Creates and reads/writes `schemora_history`. Time comes from the DB clock. |
| `MigrationPlanner` | `internal.engine` | Compares files with own rows (section 6). |
| `MigrationExecutor` | `internal.engine` | Runs one migration in or without a transaction; records SUCCESS/FAILED (section 8). |
| `Hosts` | `internal.util` | Pod name (`HOSTNAME` in Kubernetes) for the `host` column. |

## 13. Tests: what is proven

43 tests. Test names below map to the platform story.

| Acceptance criterion | Scenario | Test |
|---|---|---|
| **A1** same version in two services | `sip-service` V5 and `order-service` V5 in one DB | `a1_twoServicesCanBothHaveV1AndV5InOneDatabase` (H2), `a1_a2_a6_...` (PostgreSQL) |
| **A2** not blocked by others | `order-service` starts while history contains `kyc-service` V99 | `a2_serviceStartsNormallyWhenHistoryContainsOtherServicesMigrations` |
| **A4** own DB = shared DB | `payment-service` on its own DB and on the shared DB: same result | `a4_sameServiceAndConfigWorkOnOwnDatabaseAndOnSharedDatabase`, `a4_sameConfigOnOwnDatabaseAndSharedDatabase` |
| **A5** many pods at once | 15 pods of 3 services start together; each migration runs once | `a5_manyPodsOfSeveralServicesStartingAtOnceApplyEachMigrationExactlyOnce` |
| **A6** one view | every row has service, time, host, outcome | `a6_historyListsEveryServiceWithTimeHostAndOutcome` |
| stuck locks (P3) | pod killed while holding lock; next pod proceeds | `killedPodNeverLeavesAStuckLock` |
| failure (PostgreSQL) | half-done migration fully rolled back, retried after fix | `failedMigrationIsRolledBackCompletelyAndRetriedAfterFix` |
| failure (no transactional DDL) | FAILED row blocks only that service | `failedMigrationOnNonTransactionalDatabaseBlocksOnlyThatService` |
| rolling deploy | old pod accepts newer own version | `olderPodOfSameServiceAcceptsMigrationsAppliedByNewerPod` |
| edited file | only that service blocked | `editingAnAppliedMigrationBlocksOnlyThatService` |
| schema per service (T3) | history in `schemora` schema | `t3_schemaPerServiceWithHistoryInItsOwnSchema` |
| PostgreSQL features | `$$` functions, triggers, `CREATE INDEX CONCURRENTLY` | `postgresSpecificsFunctionsAndConcurrentIndexes` |
| Flyway compatibility | checksums equal real Flyway 9 (BOM, CRLF, unicode) | `checksumsMatchRealFlyway` |
| plus | out-of-order, duplicates, repeatables, validate mode, config errors, custom table, splitter edge cases, JAR scanning | `SchemoraH2Test`, `SqlStatementSplitterTest`, `ResourceScannerTest`, ... |

Test files: `schemora-core/src/test/java/dev/liberio/schemora/`.

## 14. Commands: end to end

### 14.1 One-time setup

```bash
# Build needs JDK 21 (each module still targets Java 8 or 17)
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
# to make it permanent:
echo 'export JAVA_HOME=$(/usr/libexec/java_home -v 21)' >> ~/.zshrc

# Docker must be running for the PostgreSQL tests (Docker Desktop / colima)
docker version
```
In IntelliJ: *Settings → Build Tools → Maven → Runner → JRE* = 21.

### 14.2 Build and test

```bash
cd ~/schemora

mvn install                                   # build everything + all 43 tests → BUILD SUCCESS
mvn -pl schemora-core test                    # only the core module
mvn -pl schemora-core test -Dtest=SchemoraH2Test            # one test class (fast, no Docker)
mvn -pl schemora-core test -Dtest=SchemoraPostgresTest      # real PostgreSQL in Docker
mvn -pl schemora-core test -Dtest='SchemoraH2Test#a1*'      # one test method
mvn install -DskipTests                       # build without tests
```

Expected end of `mvn install`:
```
[INFO] Tests run: 43, Failures: 0, Errors: 0, Skipped: 0
[INFO] Liberio Schemora Core .............................. SUCCESS
[INFO] BUILD SUCCESS
```

### 14.3 Prove it works on real Java 8

The code is compiled for Java 8; this runs the tests **on** a Java 8 JVM:
```bash
mvn -pl schemora-core test \
  -Djvm=$HOME/Library/Java/JavaVirtualMachines/corretto-1.8.0_462/Contents/Home/bin/java
```

### 14.4 Guardrails you can check

```bash
# Building on Java 8 is refused with a clear message
JAVA_HOME=$(/usr/libexec/java_home -v 1.8) mvn validate
# → "Build Schemora with JDK 21+ ..."

# Core must stay Java 8: Java 9+ APIs (var, List.of, ...) fail to compile
```

### 14.5 Try it yourself: two services, one database

This is exactly the demo whose output is shown in sections 9 and 11.

```bash
# 1. a throwaway PostgreSQL called "investments"
docker run -d --name schemora-demo-db -e POSTGRES_PASSWORD=secret -e POSTGRES_DB=investments \
  -p 55432:5432 postgres:16-alpine

# 2. migration files of two services, both with V1 and V5
mkdir -p ~/schemora-demo/sip-service ~/schemora-demo/order-service
cd ~/schemora-demo
cat > sip-service/V1__create_sip_mandates.sql <<'EOF'
CREATE TABLE sip_mandates (id BIGSERIAL PRIMARY KEY, investor_id BIGINT NOT NULL,
  scheme_code VARCHAR(20) NOT NULL, amount NUMERIC(12,2) NOT NULL, sip_day SMALLINT NOT NULL);
EOF
echo "ALTER TABLE sip_mandates ADD COLUMN step_up_percent NUMERIC(5,2) DEFAULT 0;" \
  > sip-service/V5__add_step_up.sql
cat > order-service/V1__create_mf_orders.sql <<'EOF'
CREATE TABLE mf_orders (id BIGSERIAL PRIMARY KEY, investor_id BIGINT NOT NULL,
  scheme_code VARCHAR(20) NOT NULL, order_type VARCHAR(10) NOT NULL, amount NUMERIC(14,2));
EOF
echo "ALTER TABLE mf_orders ADD COLUMN folio_number VARCHAR(30);" \
  > order-service/V5__add_folio_number.sql

# 3. a small script (jshell = Java's interactive shell; one statement per line)
cat > demo.jsh <<'EOF'
import dev.liberio.schemora.*;
import org.postgresql.ds.PGSimpleDataSource;
String dir = System.getProperty("user.dir");
PGSimpleDataSource db = new PGSimpleDataSource();
db.setUrl("jdbc:postgresql://localhost:55432/investments"); db.setUser("postgres"); db.setPassword("secret");
System.out.println(Schemora.builder().dataSource(db).serviceName("sip-service").locations("filesystem:" + dir + "/sip-service").build().migrate());
System.out.println(Schemora.builder().dataSource(db).serviceName("order-service").locations("filesystem:" + dir + "/order-service").build().migrate());
System.out.println(Schemora.builder().dataSource(db).serviceName("sip-service").locations("filesystem:" + dir + "/sip-service").build().migrate());
/exit
EOF

# 4. run it with the jar you built (mvn install) + the PostgreSQL driver
$(/usr/libexec/java_home -v 21)/bin/jshell --class-path ~/schemora/schemora-core/target/schemora-core-0.1.0-SNAPSHOT.jar:$HOME/.m2/repository/org/postgresql/postgresql/42.7.5/postgresql-42.7.5.jar demo.jsh

# 5. look at the shared history
docker exec schemora-demo-db psql -U postgres -d investments \
  -c "SELECT id, service_name, version, script, status, host FROM schemora_history ORDER BY id;"

# 6. try the failure cases: edit sip-service/V1__... and run step 4 again,
#    or add order-service/V6__broken.sql with a typo in a table name

# 7. clean up
docker rm -f schemora-demo-db && rm -rf ~/schemora-demo
```

Expected output of step 4:
```
MigrateResult{service=sip-service, applied=[V1__create_sip_mandates.sql, V5__add_step_up.sql], currentVersion=5}
MigrateResult{service=order-service, applied=[V1__create_mf_orders.sql, V5__add_folio_number.sql], currentVersion=5}
MigrateResult{service=sip-service, applied=[], currentVersion=5}
```

### 14.6 Git

```bash
git status                       # what changed
git add -A && git commit -m "..."
git push                         # → github.com/liberio-dev/schemora (private)
```

## 15. Not built yet

| Next | What it adds | Criterion |
|---|---|---|
| Flyway import (V8) | `order-service` moving from Flyway reads its rows from `flyway_schema_history`; nothing runs twice | A3 |
| Baseline (V9) | Adopt Schemora on a DB that already has tables but no history | |
| MySQL dialect | Lock (`GET_LOCK`), `DELIMITER` in the splitter | |
| Repair (V14) | Clear own FAILED rows without hand-written SQL | |
| Spring Boot starters | Add a dependency + `schemora.service-name`, done | A11 |
| F2 permissions | `order-service` may not alter `sip_mandates` unless allowed | A7–A10 |
| F3 rollback | to be designed | |

Related documents: [release-1-plan.md](release-1-plan.md) · [design-f1-versioning.md](design-f1-versioning.md) ·
[decisions.md](decisions.md)
