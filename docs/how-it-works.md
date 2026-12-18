# Schemora: What Is Built and How It Works

A walkthrough of everything built so far in `schemora-core` (F1: service-aware DB versioning), with flowcharts,
sample code, the real messages users see, and every command needed to build, test and try it.

> **About the examples.** They use a fictional online shop: several services (customers, catalog, orders,
> shipping, payments, pricing) sharing one PostgreSQL database. Service and table names are **illustrative**.

**Status (2026-12-06):** Release 1 scope built: core engine, Flyway import, baseline, repair, PostgreSQL + SQL Server +
MySQL + MariaDB, Spring Boot 2 and 3 starters, sample apps, release preparation. 100 tests, on Java 8 and Java 21,
against H2, PostgreSQL 16, SQL Server 2022, MySQL 8.4 and MariaDB 11.4. F2 permissions moved to a later release; F3 rollback not decided yet.
New parts are described in [section 16](#16-added-in-step-2-flyway-import-mysql-spring-boot).

---

## Contents

1. [The problem](#1-the-problem)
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
16. [Added in step 2: Flyway import, MySQL, Spring Boot](#16-added-in-step-2-flyway-import-mysql-spring-boot)

---

## 1. The problem

An online shop often grows from one application into many services, while still sharing **one database**
(`shop`): the customer team, the catalog team and the orders team all deploy on their own schedule, but against the
same PostgreSQL.

With Flyway, all of them write into **one** `flyway_schema_history` that has no idea which service a row belongs to:

| What happens | Effect on the platform |
|---|---|
| catalog team ships `V5__add_discount.sql`, orders team ships `V5__add_invoice_number.sql` | **Version collision.** Flyway sees two V5s. Teams start reserving version numbers in a spreadsheet. |
| `order-service` restarts and finds the catalog team's V5 in the history, which it doesn't have locally | **Refuses to start.** The catalog team's deploy just broke order placement. |
| 6 pods of 4 services restart together after a node rotation | **Race to migrate.** A pod killed mid-migration leaves a lock behind; nobody starts until someone deletes it by hand. |
| On-call at the start of a big sale: "who changed `purchase_orders` last night?" | **No answer** without digging through four repos. |

## 2. The idea in one picture

> **One shared history table, but every row is stamped with the service that owns it.
> Each service reads and validates only its own rows.**

```mermaid
flowchart LR
    subgraph DB["Shared PostgreSQL: shop"]
        H[("schemora_history<br/>catalog-service V1, V5<br/>order-service V1, V5<br/>customer-service V1..V12")]
        T1[(products)]
        T2[(purchase_orders)]
        T3[(customer_addresses)]
    end
    S1[catalog-service] -->|reads only<br/>catalog-service rows| H
    S2[order-service] -->|reads only<br/>order-service rows| H
    S3[customer-service] -->|reads only<br/>customer-service rows| H
```

A migration's identity is **(service name, version)**. `(catalog-service, 5)` and `(order-service, 5)` are different
rows, so collisions are impossible, and a service never even looks at another service's rows.

The same design works unchanged when a service has its **own** database: the history table then simply contains
one service name.

## 3. The example platform

| Service | Owns tables (illustrative) | Example migrations |
|---|---|---|
| `customer-service` | `customers`, `customer_addresses`, `wishlists` | `V1__create_customers.sql`, `V7__add_loyalty_number.sql` |
| `catalog-service` | `products`, `product_images` | `V1__create_products.sql`, `V5__add_discount.sql` |
| `order-service` | `purchase_orders`, `order_status_log` | `V1__create_purchase_orders.sql`, `V5__add_invoice_number.sql` |
| `shipping-service` | `shipments`, `delivery_slots` | `V1__create_shipments.sql` |
| `payment-service` | `payments`, `refunds` | `V1__create_payments.sql` |
| `pricing-service` | `price_history`, `price_lists` | `V1__create_price_lists.sql`, `R__latest_price_view.sql` |

Database layouts Schemora supports (all with the same code and settings):

```mermaid
flowchart TB
    subgraph T1["T1: own database"]
        P1[payment-service] --> D1[(payments DB<br/>history: payment-service)]
    end
    subgraph T2["T2: shared database"]
        K[customer-service] --> D2[(shop DB<br/>history: customer, catalog, order)]
        S[catalog-service] --> D2
        O[order-service] --> D2
    end
    subgraph T3["T3: shared DB, schema per service"]
        PF[shipping-service] --> D3[(schema shipping<br/>schema pricing<br/>schema schemora: history)]
        N[pricing-service] --> D3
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
    style a2 fill:#d4edda
    style a3 fill:#d4edda
    style s2 fill:#d4edda
    style s3 fill:#d4edda
```
All built.

## 5. How a service starts: end-to-end flow

What happens inside `Schemora.migrate()` when, say, `catalog-service` starts:

```mermaid
flowchart TD
    A([catalog-service calls migrate]) --> B[Read migration files<br/>from db/migration]
    B --> B1{File names valid?<br/>Versions unique<br/>within catalog-service?}
    B1 -- no --> X1[/SchemoraException:<br/>bad name or duplicate V5/]
    B1 -- yes --> C[Open ONE database connection]
    C --> D[Detect database:<br/>PostgreSQL or H2]
    D --> M{mode?}
    M -- VALIDATE --> V[Read catalog-service rows<br/>change nothing, no lock] --> V1{Anything pending?}
    V1 -- yes --> X2[/SchemoraException:<br/>N migrations not applied/]
    V1 -- no --> OK
    M -- MIGRATE --> E[Take migration lock<br/>wait if another pod holds it]
    E --> F[Create schemora_history<br/>if it does not exist]
    F --> G[Read ONLY catalog-service rows]
    G --> H[Planner: compare local files<br/>with catalog-service rows]
    H --> H1{Problems?<br/>edited file, FAILED row,<br/>out of order}
    H1 -- yes --> X3[/SchemoraException:<br/>only catalog-service blocked/]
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

Repeatable files (`R__latest_price_view.sql`) run after all versioned ones, and run again **whenever their content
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

At the start of a big sale, a deploy restarts 5 pods each of `customer-service`, `catalog-service` and `order-service`: 15 pods
call `migrate()` at the same moment.

```mermaid
sequenceDiagram
    participant K as customer pod 1
    participant S as catalog pod 3
    participant O as order pod 2
    participant PG as PostgreSQL
    K->>PG: pg_try_advisory_lock(key)
    PG-->>K: true (lock granted)
    S->>PG: pg_try_advisory_lock(key)
    PG-->>S: false
    O->>PG: pg_try_advisory_lock(key)
    PG-->>O: false
    Note over S,O: retry every 0.5 s,<br/>log holder every 30 s
    K->>PG: run customer migrations, write rows
    K->>PG: pg_advisory_unlock(key)
    S->>PG: pg_try_advisory_lock(key)
    PG-->>S: true
    S->>PG: run catalog migrations
    S->>PG: unlock
```

**Why an advisory lock?** It belongs to the database *connection*. If `customer pod 1` is killed (OOM, node drained)
in the middle, its connection drops and **PostgreSQL frees the lock on its own**. There is no lock row that can get
stuck, so no 2 AM manual cleanup.

```mermaid
sequenceDiagram
    participant K as customer pod 1
    participant S as catalog pod 3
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
    B -- "PostgreSQL / SQL Server: yes" --> C[All statements + history row<br/>in ONE transaction]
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
are detected and their migration runs without one, which is common for large tables like `price_history`.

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
shop=# SELECT id, service_name, version, script, status, installed_on, host
              FROM schemora_history ORDER BY id;

 id | service_name  | version | script                      | status  | installed_on        | host
----+---------------+---------+-----------------------------+---------+---------------------+---------------
  1 | catalog-service   | 1       | V1__create_products.sql | SUCCESS | 2026-12-02 09:01:12 | catalog-6d9f-x2k
  2 | catalog-service   | 5       | V5__add_discount.sql         | SUCCESS | 2026-12-02 09:01:12 | catalog-6d9f-x2k
  3 | order-service | 1       | V1__create_purchase_orders.sql    | SUCCESS | 2026-12-02 09:03:40 | order-7c4b-p9q
  4 | order-service | 5       | V5__add_invoice_number.sql    | SUCCESS | 2026-12-02 09:03:40 | order-7c4b-p9q
  5 | pricing-service   |         | R__latest_price_view.sql      | SUCCESS | 2026-12-02 09:05:02 | pricing-58aa-t1m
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
catalog-service/src/main/resources/db/migration/
├── V1__create_products.sql
├── V5__add_discount.sql
└── R__active_products_view.sql

order-service/src/main/resources/db/migration/
├── V1__create_purchase_orders.sql
└── V5__add_invoice_number.sql            <- also V5: no conflict with catalog-service
```

```sql
-- catalog-service: V1__create_products.sql
CREATE TABLE products (
  id          BIGSERIAL PRIMARY KEY,
  category_id BIGINT        NOT NULL,
  sku VARCHAR(20)   NOT NULL,
  amount      NUMERIC(12,2) NOT NULL,
  stock_qty     SMALLINT      NOT NULL CHECK (stock_qty >= 0),
  status      VARCHAR(20)   NOT NULL DEFAULT 'ACTIVE'
);
```

```sql
-- catalog-service: V5__add_discount.sql   (seasonal discount)
ALTER TABLE products ADD COLUMN discount_percent NUMERIC(5,2) DEFAULT 0;
```

```sql
-- catalog-service: R__active_products_view.sql   (re-runs whenever edited)
CREATE OR REPLACE VIEW active_products AS
SELECT category_id, sku, amount, stock_qty
FROM products WHERE status = 'ACTIVE';
```

```sql
-- order-service: V1__create_purchase_orders.sql
CREATE TABLE purchase_orders (
  id          BIGSERIAL PRIMARY KEY,
  category_id BIGINT        NOT NULL,
  sku VARCHAR(20)   NOT NULL,
  order_type  VARCHAR(10)   NOT NULL,  -- PURCHASE / REDEMPTION / SWITCH
  amount      NUMERIC(14,2),
  units       NUMERIC(18,4),
  created_at  TIMESTAMPTZ   NOT NULL DEFAULT now()
);
```

```sql
-- order-service: V5__add_invoice_number.sql
ALTER TABLE purchase_orders ADD COLUMN invoice_number VARCHAR(30);
```

PostgreSQL features the splitter handles correctly (semicolons inside the function body, a concurrent index on a
big table):

```sql
-- pricing-service: V3__price_audit_trigger.sql
CREATE FUNCTION touch_price() RETURNS trigger AS $$
BEGIN
  NEW.updated_at := now();
  RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER price_touch BEFORE UPDATE ON price_history
  FOR EACH ROW EXECUTE FUNCTION touch_price();
```

```sql
-- pricing-service: V4__index_price_date.sql   (runs outside a transaction automatically)
CREATE INDEX CONCURRENTLY price_history_date_idx ON price_history (sku, price_date);
```

### 10.2 Using it from Java (works today)

```java
import dev.liberio.schemora.HistoryEntry;
import dev.liberio.schemora.MigrateResult;
import dev.liberio.schemora.Schemora;

DataSource shopDb = ...; // HikariCP, PGSimpleDataSource, ...

// at startup of catalog-service
MigrateResult result = Schemora.builder()
        .dataSource(shopDb)
        .serviceName("catalog-service")          // required, permanent identity
        .build()                              // locations default: classpath:db/migration
        .migrate();

result.getAppliedMigrations();  // [V1__create_products.sql, V5__add_discount.sql]
result.getCurrentVersion();     // "5"
```

All options:

```java
Schemora schemora = Schemora.builder()
        .dataSource(shopDb)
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
Schemora.builder().dataSource(shopDb).serviceName("customer-service")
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
  enabled: true                   # required
  service-name: catalog-service
```
No Java code needed: it will run automatically before JPA starts.

## 11. What users see: real log and error messages

All messages below were produced by the real code (paths shortened).

**Normal start**
```
INFO: Schemora: service 'order-service' has 2 pending migration(s) on PostgreSQL.
INFO: Schemora: applied V1__create_purchase_orders.sql (7 ms)
INFO: Schemora: applied V5__add_invoice_number.sql (2 ms)
INFO: Schemora: service 'order-service' applied 2 migration(s), now at version 5.
```

**Restart, nothing to do**
```
INFO: Schemora: service 'catalog-service' is up to date at version 5.
```

**Someone edited an already-applied file**
```
dev.liberio.schemora.SchemoraException: Service 'catalog-service' cannot migrate (other services are not affected):
  - classpath:db/migration/V1__create_products.sql was changed after it was applied on
    2026-12-02T16:29:39Z (checksum -63718831 in history, 1174578666 now). Applied migrations must not be
    edited: revert the change and put it in a new migration.
```

**A migration fails on PostgreSQL (typo `purchase_ordrs`)**
```
dev.liberio.schemora.SchemoraException: Migration classpath:db/migration/V6__add_shipping_fee.sql of service
'order-service' failed at statement #2 of 2:
    ALTER TABLE purchase_ordrs ADD COLUMN shipping_fee NUMERIC(5,2)
  Error: ERROR: relation "purchase_ordrs" does not exist (SQL state 42P01)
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
  - version 5 is used twice: classpath:db/migration/V5__add_discount.sql and
    classpath:db/migration/V5__add_pause_flag.sql
Versions only need to be unique within one service; rename one of the files.
```

**Typo in a file name** (would otherwise be silently skipped)
```
Invalid migration file name 'V6_add_shipping_fee.sql': missing '__' between version and description,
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
| **A1** same version in two services | `catalog-service` V5 and `order-service` V5 in one DB | `a1_twoServicesCanBothHaveV1AndV5InOneDatabase` (H2), `a1_a2_a6_...` (PostgreSQL) |
| **A2** not blocked by others | `order-service` starts while history contains `customer-service` V99 | `a2_serviceStartsNormallyWhenHistoryContainsOtherServicesMigrations` |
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
# 1. a throwaway PostgreSQL called "shop"
docker run -d --name schemora-demo-db -e POSTGRES_PASSWORD=secret -e POSTGRES_DB=shop \
  -p 55432:5432 postgres:16-alpine

# 2. migration files of two services, both with V1 and V5
mkdir -p ~/schemora-demo/catalog-service ~/schemora-demo/order-service
cd ~/schemora-demo
cat > catalog-service/V1__create_products.sql <<'EOF'
CREATE TABLE products (id BIGSERIAL PRIMARY KEY, category_id BIGINT NOT NULL,
  sku VARCHAR(20) NOT NULL, amount NUMERIC(12,2) NOT NULL, stock_qty SMALLINT NOT NULL);
EOF
echo "ALTER TABLE products ADD COLUMN discount_percent NUMERIC(5,2) DEFAULT 0;" \
  > catalog-service/V5__add_discount.sql
cat > order-service/V1__create_purchase_orders.sql <<'EOF'
CREATE TABLE purchase_orders (id BIGSERIAL PRIMARY KEY, category_id BIGINT NOT NULL,
  sku VARCHAR(20) NOT NULL, order_type VARCHAR(10) NOT NULL, amount NUMERIC(14,2));
EOF
echo "ALTER TABLE purchase_orders ADD COLUMN invoice_number VARCHAR(30);" \
  > order-service/V5__add_invoice_number.sql

# 3. a small script (jshell = Java's interactive shell; one statement per line)
cat > demo.jsh <<'EOF'
import dev.liberio.schemora.*;
import org.postgresql.ds.PGSimpleDataSource;
String dir = System.getProperty("user.dir");
PGSimpleDataSource db = new PGSimpleDataSource();
db.setUrl("jdbc:postgresql://localhost:55432/shop"); db.setUser("postgres"); db.setPassword("secret");
System.out.println(Schemora.builder().dataSource(db).serviceName("catalog-service").locations("filesystem:" + dir + "/catalog-service").build().migrate());
System.out.println(Schemora.builder().dataSource(db).serviceName("order-service").locations("filesystem:" + dir + "/order-service").build().migrate());
System.out.println(Schemora.builder().dataSource(db).serviceName("catalog-service").locations("filesystem:" + dir + "/catalog-service").build().migrate());
/exit
EOF

# 4. run it with the jar you built (mvn install) + the PostgreSQL driver
$(/usr/libexec/java_home -v 21)/bin/jshell --class-path ~/schemora/schemora-core/target/schemora-core-0.1.0-SNAPSHOT.jar:$HOME/.m2/repository/org/postgresql/postgresql/42.7.5/postgresql-42.7.5.jar demo.jsh

# 5. look at the shared history
docker exec schemora-demo-db psql -U postgres -d shop \
  -c "SELECT id, service_name, version, script, status, host FROM schemora_history ORDER BY id;"

# 6. try the failure cases: edit catalog-service/V1__... and run step 4 again,
#    or add order-service/V6__broken.sql with a typo in a table name

# 7. clean up
docker rm -f schemora-demo-db && rm -rf ~/schemora-demo
```

Expected output of step 4:
```
MigrateResult{service=catalog-service, applied=[V1__create_products.sql, V5__add_discount.sql], currentVersion=5}
MigrateResult{service=order-service, applied=[V1__create_purchase_orders.sql, V5__add_invoice_number.sql], currentVersion=5}
MigrateResult{service=catalog-service, applied=[], currentVersion=5}
```

### 14.6 Git

```bash
git status                       # what changed
git add -A && git commit -m "..."
git push                         # → github.com/liberio-dev/schemora (private)
```

## 15. Not built yet

| Item | Status |
|---|---|
| F2 permissions (table ownership) | Moved to a later release (decision S3) |
| F3 rollback | Waiting for a decision (scope and trigger) |
| Publishing to Maven Central | Prepared; needs the `dev.liberio` namespace verified, a GPG key and a Central token |
| Oracle, SQL Server, Spring Boot 4, Java migrations, placeholders, callbacks | Later |

## 16. Added in step 2: Flyway import, MySQL, Spring Boot

### 16.1 Switching from Flyway (A3)

`order-service` ran on plain Flyway for two years; its `flyway_schema_history` says V1..V40 are applied. Without
help, Schemora would run `V1__create_purchase_orders.sql` again and crash. On the service's **first** start:

```mermaid
flowchart TD
    A[order-service starts, no rows in schemora_history] --> B{flyway_schema_history exists?}
    B -- no --> BL{baseline version set?}
    B -- yes --> C[Compare each Flyway row with local files:<br/>version + script name + checksum]
    C --> D{Every Flyway SQL row<br/>matches order-service?}
    D -- "yes: dedicated table" --> E[Import all rows,<br/>incl. Flyway baseline]
    D -- "no: shared table" --> F{Rows matching by name<br/>but NOT by checksum?}
    F -- yes --> X[/Stop and explain:<br/>never guess/]
    F -- no --> G[Import exact matches only;<br/>leave other services' rows alone]
    E --> H[(schemora_history:<br/>type IMPORTED, host '(flyway)',<br/>original timestamps)]
    G --> H
    BL -- yes --> I[(BASELINE row: V1..Vn<br/>treated as existing)]
    BL -- no --> J[Run all migrations normally]
    H --> K[Normal planning: only new files run]
    I --> K
```

The Flyway table is only **read**, never changed. Example log:

```
Schemora: 4 row(s) of flyway_schema_history belong to other services and were left alone.
Schemora: taking over 2 migration(s) of service 'catalog-service' from Flyway table flyway_schema_history
          (the Flyway table is not modified).
```

### 16.2 Baseline and repair

```java
// a database created by hand: tables of V1..V2 already exist
Schemora.builder().dataSource(paymentsDb).serviceName("payment-service")
        .baselineVersion("2").build().migrate();        // records BASELINE V2, runs only V3+

// after fixing a failed MySQL migration by hand, or a harmless comment edit
RepairResult r = schemora.repair();   // only this service's rows: removes FAILED rows, realigns checksums
```

### 16.3 MySQL and MariaDB

| | PostgreSQL | MySQL / MariaDB |
|---|---|---|
| Lock | `pg_advisory_lock` | `GET_LOCK` (name includes the database, because MySQL lock names are server-wide) |
| Failed migration | rolled back, no row | `FAILED` row, only that service blocked, then `repair()` |
| Splitter extras | `$$` bodies, `E'..'` strings | `DELIMITER //`, backticks, `#` comments, backslash escapes |

```sql
-- pricing-service: V2__add_price_procedure.sql (MySQL)
DELIMITER //
CREATE PROCEDURE add_price(IN c VARCHAR(20), IN n DECIMAL(12,4))
BEGIN
  INSERT INTO price_history VALUES (c, n);
END //
DELIMITER ;
```

### 16.3a Microsoft SQL Server (2016+, Azure SQL)

| | SQL Server |
|---|---|
| Lock | `sp_getapplock` with `@LockOwner = 'Session'`: freed by SQL Server when the pod's connection dies |
| Failed migration | rolled back, no row (SQL Server can roll back DDL, same as PostgreSQL) |
| Splitter extras | `GO` lines end a batch (as in SSMS), `[bracket]` names, `N'..'` strings, nested comments. A `CREATE [OR ALTER] PROCEDURE / FUNCTION / TRIGGER / VIEW` runs to the next `GO` (or end of file), so the `;` inside its body never splits it |
| Not in a transaction | `CREATE/ALTER/DROP DATABASE`, `BACKUP`, `RESTORE`, `RECONFIGURE`, full-text catalog/index statements |
| History table | `NVARCHAR` columns, `DATETIMEOFFSET(3)`, and a *filtered* unique index `(service_name, version) WHERE version IS NOT NULL`, because SQL Server would otherwise treat all `NULL` versions (repeatable migrations) as duplicates |

```sql
-- pricing-service: V2__add_price_procedure.sql (SQL Server), written exactly as in SSMS
CREATE OR ALTER PROCEDURE dbo.add_price @c NVARCHAR(20), @n DECIMAL(12,4)
AS
BEGIN
  SET NOCOUNT ON;
  INSERT INTO price_history (code, price) VALUES (@c, @n);
END;
GO
EXEC dbo.add_price N'SKU-1001', 52.1834;
```

`GO 5` (repeat a batch) is rejected with a clear message. JDBC URL example:
`jdbc:sqlserver://shared-db:1433;databaseName=shop;encrypt=true`.

### 16.4 Spring Boot starters

```mermaid
sequenceDiagram
    participant Boot as Spring Boot startup
    participant EPP as SchemoraFlywayEnvironmentPostProcessor
    participant AC as SchemoraAutoConfiguration
    participant INIT as SchemoraMigrationInitializer
    participant JPA as Hibernate / JdbcTemplate
    Boot->>EPP: read environment
    EPP-->>Boot: spring.flyway.enabled=false (lowest priority)
    Boot->>AC: DataSource ready
    AC->>INIT: create Schemora from schemora.* properties
    INIT->>INIT: migrate() (lock, import, apply)
    Note over JPA: waits: DatabaseInitializerDetector<br/>makes it depend on INIT
    INIT-->>JPA: done
    JPA->>JPA: ddl-auto=validate finds the tables
```

| Class (boot2 / boot3 package) | Job |
|---|---|
| `SchemoraProperties` | `schemora.*` settings (IDE auto-completion included) |
| `SchemoraAutoConfiguration` | Builds `Schemora` beans from the app's DataSource (+ `schemora.targets`) |
| `SchemoraMigrationInitializer` | Runs `migrate()` during startup |
| `SchemoraDatabaseInitializerDetector` | Makes JPA, JdbcTemplate, ... wait for migrations (Boot's official hook) |
| `SchemoraFlywayEnvironmentPostProcessor` | Switches Spring Boot's own Flyway off (Q5) |

Registration: Boot 3 `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`,
Boot 2 `META-INF/spring.factories`.

`application.yml` of a catalog service with an extra reporting database:

```yaml
spring:
  application:
    name: catalog-service
  datasource:
    url: jdbc:postgresql://shared-db:5432/shop

schemora:
  enabled: true
  service-name: catalog-service
  targets:
    reporting:
      data-source: reportingDataSource      # bean name
      locations: classpath:db/reporting
```

### 16.5 Sample apps (`schemora-sample-boot2`, `schemora-sample-boot3`)

A minimal catalog service: JPA entity `Product`, migrations `V1__create_products.sql` and `V5__add_discount.sql`,
Hibernate `ddl-auto: validate` (it would crash if Schemora had not created the tables first). Tests prove a fresh
database and the switch from Flyway. Run them as real apps:

```bash
docker run -d --name schemora-demo-db -e POSTGRES_PASSWORD=secret -e POSTGRES_DB=shop \
  -p 55432:5432 postgres:16-alpine
mvn install -DskipTests
# Boot 2 on Java 8
$HOME/Library/Java/JavaVirtualMachines/corretto-1.8.0_462/Contents/Home/bin/java \
  -jar schemora-sample-boot2/target/schemora-sample-boot2-0.1.0-SNAPSHOT.jar
# Boot 3 on Java 21 (same service, "upgraded": reports up to date)
$(/usr/libexec/java_home -v 21)/bin/java -jar schemora-sample-boot3/target/schemora-sample-boot3-0.1.0-SNAPSHOT.jar
docker rm -f schemora-demo-db
```

### 16.6 More commands

```bash
mvn -pl schemora-core test -Dtest=SchemoraMySqlTest          # MySQL 8.4 + MariaDB 11.4 in Docker
mvn -pl schemora-core test -Dtest=SchemoraSqlServerTest      # SQL Server 2022 in Docker (~3 min on Apple silicon)
mvn -pl schemora-core test -Dtest=FlywayImportBaselineRepairTest
mvn -pl schemora-spring-boot3-autoconfigure test               # Spring wiring
mvn -Prelease -Dgpg.skip -DskipTests package                   # dry run of the Central release build
```

### 16.7 Tests now

| Module | Tests | Against |
|---|---|---|
| schemora-core | 82 | H2, PostgreSQL 16, SQL Server 2022, MySQL 8.4, MariaDB 11.4, real Flyway 9 |
| boot2 / boot3 autoconfigure | 6 + 6 | H2, Spring context |
| sample boot2 / boot3 | 3 + 3 | PostgreSQL 16, full Spring Boot app with JPA |

Related documents: [release-1-plan.md](release-1-plan.md) · [design-f1-versioning.md](design-f1-versioning.md) ·
[decisions.md](decisions.md)
