# Schemora

**Database schema migrations for microservices that share a database.**

[![CI](https://github.com/liberio-dev/schemora/actions/workflows/ci.yml/badge.svg)](https://github.com/liberio-dev/schemora/actions/workflows/ci.yml)
![Java](https://img.shields.io/badge/Java-8%2B-blue)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-2.5%20%7C%203%20%7C%204-brightgreen)
![License](https://img.shields.io/badge/License-Apache%202.0-blue)

Schemora versions your database schema the way Flyway does, with plain SQL files such as `V1__create_orders.sql`.
Unlike Flyway, it is built for **several independently deployed services that share one relational database**.
Every service keeps its own migration history, so teams never coordinate version numbers, and one team's deploy
can never block another team's service from starting.

It works just as well for a service that has a database to itself, so you can adopt it before, during and after
splitting a monolith.

> **Status:** pre-release `0.1.0-SNAPSHOT`. Not yet published to Maven Central; see [Installation](#installation).

---

## Contents

- [Why Schemora](#why-schemora)
- [Features](#features)
- [How it works](#how-it-works)
- [Quick start](#quick-start)
- [Installation](#installation)
- [Configuration reference](#configuration-reference)
- [Guides](#guides)
  - [Writing migrations](#writing-migrations)
  - [Separate credentials for migrations](#separate-credentials-for-migrations)
  - [Switching from Flyway](#switching-from-flyway)
  - [Adopting Schemora on an existing database](#adopting-schemora-on-an-existing-database)
  - [Several databases in one service](#several-databases-in-one-service)
  - [Validating instead of migrating](#validating-instead-of-migrating)
  - [When a migration fails](#when-a-migration-fails)
  - [Editing a migration that already ran](#editing-a-migration-that-already-ran)
  - [Using Schemora without Spring](#using-schemora-without-spring)
- [The history table](#the-history-table)
- [Supported platforms](#supported-platforms)
- [Known limitations](#known-limitations)
- [FAQ](#faq)
- [Building from source](#building-from-source)
- [License](#license)

---

## Why Schemora

Flyway and Liquibase assume that **one application owns the whole schema** and keeps **one list of versions**.
When several services share a database, a common situation while splitting a monolith, that assumption causes
real incidents:

| Situation | With a single shared Flyway history | With Schemora |
|---|---|---|
| The `orders` team and the `billing` team both ship a `V5` | Version collision. Teams start reserving version numbers in a spreadsheet. | Both `V5`s are valid: a migration is identified by *(service, version)*. |
| `orders` restarts and finds `billing`'s migrations in the history | Validation fails and `orders` refuses to start. | Each service reads and validates only its own rows. |
| 20 pods start at once and one is killed mid-migration | A lock row can stay behind and block every deploy until someone removes it. | The database's own session lock is released automatically when the pod dies. |
| "Who changed the schema last night?" | Dig through several repositories. | `SELECT * FROM schemora_history`: every service, file, time, pod and database user. |
| The application is compromised through SQL injection | The application's user is allowed to `DROP TABLE`. | Migrations can run as a separate user; the application's user can only read and write data. |

## Features

**Built for shared databases**
- **Service-aware history.** One shared history table in which every row records the service it belongs to.
- **Independent version numbers.** Teams version their migrations freely; `orders V5` and `billing V5` coexist.
- **Isolation.** A broken or edited migration blocks only the service it belongs to, never its neighbours.
- **One audit view.** A single table shows every change by every service, with time, pod and database user.

**Safe by default**
- **Transactional migrations.** On PostgreSQL and SQL Server a failed migration is rolled back completely, together
  with its history row.
- **No stuck locks.** PostgreSQL advisory locks, SQL Server `sp_getapplock` and MySQL `GET_LOCK` are tied to the
  connection and released by the database itself if a pod dies.
- **Tamper detection.** Every applied file is checksummed; changing an applied migration stops that service with a
  clear explanation.
- **No `clean` command,** deliberately: in a shared database it would drop other services' tables.

**Secure**
- **Separate migration credentials.** Run migrations as a schema owner while the application connects as a user that
  cannot alter or drop tables. Passwords are never logged.

**Easy to adopt**
- **Flyway-compatible files.** Same `V1__name.sql` / `R__name.sql` naming, same `db/migration` folder, same
  checksums: no file needs to change.
- **Automatic Flyway takeover.** On first start a service imports its rows from `flyway_schema_history`, even a
  table shared by several services, so nothing runs twice.
- **Baseline** for existing databases that were created by hand or by Hibernate.
- **Rolling deployments.** An older pod accepts migrations that a newer pod of the same service already applied.

**Fits your stack**
- **Spring Boot starters** for Spring Boot 2.5 – 2.7, 3.x and 4.x, with IDE auto-completion for every property.
- **Runs before your data layer.** JPA/Hibernate, `JdbcTemplate`, jOOQ and friends start only after migrations
  have finished.
- **Plain Java core.** Java 8+, JDBC only, **zero runtime dependencies**.
- **PostgreSQL, SQL Server / Azure SQL, MySQL and MariaDB,** including PostgreSQL `$$` function bodies, SQL Server
  `GO` batches and MySQL `DELIMITER` blocks.

## How it works

```mermaid
flowchart LR
    subgraph DB["Shared database"]
        H[("schemora_history<br/>orders V1, V5<br/>billing V1, V5<br/>customers V1..V12")]
        T1[(orders tables)]
        T2[(billing tables)]
        T3[(customer tables)]
    end
    S1[orders service] -->|reads and writes<br/>only 'orders' rows| H
    S2[billing service] -->|reads and writes<br/>only 'billing' rows| H
    S3[customers service] -->|reads and writes<br/>only 'customers' rows| H
```

When a service starts, Schemora:

1. reads the service's migration files from `db/migration`;
2. takes the database lock, so pods of every service migrate one at a time;
3. creates `schemora_history` if it does not exist yet;
4. on the service's very first run, imports its Flyway history or records a baseline, if configured;
5. compares the files with **this service's rows only**, and stops with a clear message if an applied file was
   changed or is missing;
6. applies pending migrations in version order, each one recorded in the history;
7. releases the lock, after which the rest of the application starts.

## Quick start

**1. Add the starter** for your Spring Boot version:

```xml
<!-- Spring Boot 4.x (Java 17+) -->
<dependency>
    <groupId>dev.liberio</groupId>
    <artifactId>schemora-spring-boot4-starter</artifactId>
    <version>0.1.0-SNAPSHOT</version>
</dependency>
```

| Spring Boot | Artifact | Java |
|---|---|---|
| 4.x | `schemora-spring-boot4-starter` | 17+ |
| 3.x | `schemora-spring-boot3-starter` | 17+ |
| 2.5 – 2.7 | `schemora-spring-boot2-starter` | 8+ |

**2. Name the service** in `application.yml` (or `application.properties`):

```yaml
schemora:
  service-name: orders
```

**3. Add migrations** to `src/main/resources/db/migration`:

```
db/migration/
├── V1__create_orders.sql
├── V2__add_status.sql
└── R__orders_summary_view.sql
```

**4. Start the application.** Schemora migrates before anything else touches the database:

```
Schemora: service 'orders' has 2 pending migration(s) on PostgreSQL.
Schemora: applied V1__create_orders.sql (7 ms)
Schemora: applied V2__add_status.sql (2 ms)
Schemora: service 'orders' applied 2 migration(s), now at version 2.
```

A `billing` service using the same database does exactly the same with `service-name: billing`.

## Installation

Schemora is not on Maven Central yet. Until it is, use one of these:

**Build it locally** (requires JDK 21 and Maven):

```bash
git clone https://github.com/liberio-dev/schemora.git
cd schemora
mvn install -DskipTests       # installs 0.1.0-SNAPSHOT into ~/.m2
```

**Or use a CI build.** Every push to `staging` or `prod` produces a Maven repository bundle. Download it from the
GitHub Actions run (**Artifacts**, or `gh run download <run-id>`), unzip it to e.g. `~/schemora-repo`, and add it
to your project:

```xml
<repositories>
    <repository>
        <id>schemora-staging</id>
        <url>file://${user.home}/schemora-repo</url>
        <snapshots><enabled>true</enabled></snapshots>
    </repository>
</repositories>
```

## Configuration reference

All properties live under `schemora.*`. IDEs such as IntelliJ IDEA auto-complete them, with descriptions.

| Property | Default | Description |
|---|---|---|
| `schemora.service-name` | *required* | Permanent name of this service: lowercase letters, digits, `-` and `_`. Part of every history row's key: renaming it makes Schemora treat the service as new. |
| `schemora.enabled` | `true` | Set to `false` to turn Schemora off. |
| `schemora.locations` | `classpath:db/migration` | Where migration files are. Also `filesystem:/path`. Sub-folders are scanned. |
| `schemora.mode` | `migrate` | `validate` changes nothing and fails startup if anything is pending. |
| `schemora.out-of-order` | `false` | Allow a migration lower than this service's highest applied version (a hotfix `V5.1` after `V6`). |
| `schemora.lock-timeout` | `10m` | How long to wait for another pod that is migrating. |
| `schemora.user` | – | Database user that runs migrations instead of the application's. See [Separate credentials](#separate-credentials-for-migrations). |
| `schemora.password` | – | Password of `schemora.user`. Never logged. |
| `schemora.url` | `spring.datasource.url` | JDBC URL of the separate migration connection. |
| `schemora.history.schema` | current schema | Schema (MySQL: database) of the history table. **Must be the same in every service.** |
| `schemora.history.table` | `schemora_history` | Name of the history table. **Must be the same in every service.** |
| `schemora.flyway-import.enabled` | `true` | Import this service's rows from Flyway's history on its first run. |
| `schemora.flyway-import.table` | `flyway_schema_history` | Flyway table to import from. |
| `schemora.flyway-import.schema` | current schema | Schema of the Flyway table. |
| `schemora.baseline.version` | – | For an existing database without history: "everything up to this version already exists". |
| `schemora.baseline.description` | `Baseline` | Description stored with the baseline row. |
| `schemora.disable-spring-flyway` | `true` | Switch off Spring Boot's own Flyway auto-configuration, so the two never both migrate. |
| `schemora.targets.<name>.data-source` | – | Bean name of an additional `DataSource` this service migrates. |
| `schemora.targets.<name>.locations` | – | Migration folder for that database. |

## Guides

### Writing migrations

| File name | Kind | Behaviour |
|---|---|---|
| `V5__add_status.sql` | Versioned | Runs once, in version order. Versions compare numerically: `1 < 1.1 < 2 < 10`. `V5_1__fix.sql` is version 5.1. |
| `R__orders_view.sql` | Repeatable | Runs after all versioned migrations, and again whenever its content changes. Ideal for views and functions. |

- Versions only need to be unique **within one service**.
- Database-specific syntax works as in your usual tools: PostgreSQL `$$ ... $$` bodies, SQL Server `GO` batches
  (procedures, triggers and views written as in SSMS), MySQL `DELIMITER //` blocks.
- Statements that cannot run in a transaction (PostgreSQL `CREATE INDEX CONCURRENTLY`, SQL Server
  `ALTER DATABASE`, ...) are detected and run without one.

### Separate credentials for migrations

By default Schemora migrates through the application's own connection, so the application's database user must be
allowed to create, alter and drop tables. If the application is ever compromised, through SQL injection or a leaked
password, the attacker gets those rights too.

Give migrations a user of their own:

```yaml
spring:
  datasource:
    username: app                       # can only read and write data
    password: ${APP_DB_PASSWORD}

schemora:
  service-name: orders
  user: migrator                        # owns the schema
  password: ${MIGRATOR_DB_PASSWORD}
```

At startup Schemora opens one connection as `migrator`, applies the migrations and closes it. The application only
ever uses `app`. The history's `installed_by` column records which user applied each migration.

| You set | Schemora |
|---|---|
| `schemora.user` | Migrates as that user, on `schemora.url` or else `spring.datasource.url`. The application's password is never sent for it. |
| only `schemora.url` | Migrates on that URL as the application's user. |
| only `schemora.password` | Fails startup: this is almost certainly a mistake. |

**The database enforces the protection, not Schemora.** Schemora only decides which user connects. Set up the
permissions once, as an administrator. For PostgreSQL:

```sql
CREATE ROLE migrator LOGIN PASSWORD '...';
CREATE ROLE app      LOGIN PASSWORD '...';
ALTER DATABASE shop OWNER TO migrator;   -- PostgreSQL 15+: migrator then also owns the public schema
-- PostgreSQL 14 and older: also run  REVOKE CREATE ON SCHEMA public FROM PUBLIC;
```

Then let the application use every table `migrator` creates, in your first migration:

```sql
-- V1__grant_app.sql
ALTER DEFAULT PRIVILEGES FOR ROLE migrator IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO app;
ALTER DEFAULT PRIVILEGES FOR ROLE migrator IN SCHEMA public GRANT USAGE, SELECT ON SEQUENCES TO app;
```

From then on `app` can read and write data, but `DROP`, `ALTER`, `TRUNCATE`, `CREATE TABLE` and any change to
`schemora_history` fail with "must be owner" or "permission denied". This exact setup is covered by an automated
test against a real PostgreSQL.

### Switching from Flyway

1. Replace the Flyway dependency with the Schemora starter. You may also keep Flyway on the class path: Schemora
   switches off Spring Boot's Flyway auto-configuration and logs a warning.
2. Set `schemora.service-name`.
3. Deploy. On first start the service takes over its rows from `flyway_schema_history` and runs nothing twice:

```
Schemora: taking over 12 migration(s) of service 'orders' from Flyway table flyway_schema_history
          (the Flyway table is not modified).
```

How Flyway rows are matched to a service:

- **The Flyway table belongs to this service only:** everything is imported, including Flyway baselines.
- **One Flyway table shared by several services:** a row belongs to this service when its version, file name
  **and checksum** match one of the service's files. Other services' rows are left alone; each service takes its
  own rows when it switches. If a row matches by version and name but not by checksum, Schemora stops and explains
  instead of guessing.

The Flyway table is never modified. Drop it once every service has switched.

### Adopting Schemora on an existing database

For a database that already contains a service's tables but no migration history (created by hand or by
Hibernate), tell Schemora which version the database already matches:

```yaml
schemora:
  service-name: orders
  baseline:
    version: 3          # V1..V3 already exist: record them, do not run them
```

Migrations up to that version are recorded as already applied; later ones run normally. Use this only for existing
databases: on an empty database it would skip creating tables.

### Several databases in one service

The main `DataSource` (the only one, or the `@Primary` one) is migrated from `schemora.locations`. Add other
databases as named targets:

```yaml
schemora:
  service-name: orders
  targets:
    reporting:
      data-source: reportingDataSource   # bean name
      locations: classpath:db/reporting
```

### Validating instead of migrating

Where schema changes are applied by a separate step, such as a deployment job, let application pods only check:

```yaml
schemora:
  mode: validate
```

In `validate` mode Schemora changes nothing, takes no lock, and fails startup if any migration is pending or an
applied file was changed.

### When a migration fails

| Database | What happens | What to do |
|---|---|---|
| PostgreSQL, SQL Server | The migration and its history row are one transaction: everything is rolled back and nothing is recorded. | Fix the file and restart. |
| MySQL, MariaDB | DDL commits immediately, so earlier statements stay applied. A `FAILED` row is recorded and **only this service** is blocked. | Fix the database by hand, call `repair()` to remove this service's `FAILED` rows, and restart. |

```java
@Autowired
Schemora schemora;

schemora.repair();   // only ever touches this service's rows
```

### Editing a migration that already ran

Schemora stores a checksum of every applied file, calculated exactly like Flyway's. **Any** change to the text of
an applied file stops that service at startup, including whitespace, indentation and comments; only line endings
(CRLF/LF) and a byte-order mark are ignored. This catches accidental edits before the files and the database drift
apart.

- **The change matters** (a new column, a renamed table): restore the original file from version control and put
  the change in a new migration.
- **The change is harmless** (a comment, formatting): call `schemora.repair()` once to accept the new checksum.

Tip: exclude `db/migration` from your IDE's automatic code formatting.

### Using Schemora without Spring

Add `schemora-core` and call it directly:

```java
MigrateResult result = Schemora.builder()
        .dataSource(dataSource)              // or .dataSource(jdbcUrl, user, password)
        .serviceName("orders")
        .build()
        .migrate();
```

The builder supports every option listed in the configuration reference. A service with several databases creates
one `Schemora` instance per database.

## The history table

Schemora creates `schemora_history` automatically:

```sql
SELECT service_name, version, script, status, installed_by, installed_on, host
FROM schemora_history ORDER BY id;
```

```
 service_name | version | script                  | status  | installed_by | installed_on        | host
--------------+---------+-------------------------+---------+--------------+---------------------+----------------
 orders       | 1       | V1__create_orders.sql   | SUCCESS | migrator     | 2026-12-02 10:00:01 | orders-7f9c-x2
 orders       | 5       | V5__add_status.sql      | SUCCESS | migrator     | 2026-12-02 10:00:01 | orders-7f9c-x2
 billing      | 1       | V1__create_invoices.sql | SUCCESS | migrator     | 2026-12-02 10:03:12 | billing-5d2a-k8
 billing      | 5       | V5__add_tax.sql         | SUCCESS | migrator     | 2026-12-02 10:03:12 | billing-5d2a-k8
```

`host` is the pod name (`HOSTNAME`), `installed_by` the database user, and `installed_on` comes from the database
clock. From code, inject the `Schemora` bean and call `history()`.

## Supported platforms

| | Supported |
|---|---|
| Java | 8+ for `schemora-core` and the Boot 2 starter; 17+ for the Boot 3 and Boot 4 starters |
| Spring Boot | 2.5 – 2.7, 3.x, 4.x |
| Databases | PostgreSQL 10+, SQL Server 2016+ / Azure SQL Database, MySQL 8+, MariaDB 10.5+, H2 (tests only) |

The core engine is tested against real PostgreSQL, SQL Server, MySQL and MariaDB databases (Testcontainers). The
Spring Boot 2 and 3 starters are additionally tested with sample applications on real databases; the Spring Boot 4
starter is currently tested on Spring Boot 4.2 with H2.

## Known limitations

- **One lock per database.** Services migrate one after another so they never alter tables at the same moment.
  Startup waits are short because migrations are rare.
- **PgBouncer in transaction-pooling mode** breaks session locks. Give Schemora a direct or session-pooled
  connection.
- **MySQL / MariaDB cannot roll back DDL,** so a failed migration may be partly applied (see
  [When a migration fails](#when-a-migration-fails)). History timestamps on MySQL use `TIMESTAMP`, valid until 2038.
- **H2** locking only works within one JVM. Use H2 for tests only.
- **SQL Server:** `GO n` (repeat a batch) and `sqlcmd` variables (`$(name)`) are not supported.
- **Not supported yet:** Java-based migrations, placeholders, callbacks, undo migrations, Oracle.
- **Renaming a service** makes it a new service. Keep `service-name` stable.

## FAQ

**Can I use Schemora when my service has its own database?**
Yes. The configuration is identical; the history simply contains one service.

**Do I need to change my Flyway migration files?**
No. File names, folder and checksums are compatible, and existing Flyway history is imported automatically.

**What if two pods of the same service start at the same time?**
One migrates while the other waits for the lock (up to `schemora.lock-timeout`), then finds nothing left to do.

**Can one service see or break another service's migrations?**
No. A service validates and repairs only its own rows. A failure blocks only the service it belongs to.

**Does Schemora protect against someone running `DROP TABLE` by hand?**
No tool can. Use database permissions (see [Separate credentials](#separate-credentials-for-migrations)) and
backups with point-in-time recovery.

## Building from source

Requires JDK 21 (modules still target Java 8 or 17) and Docker for the database tests.

```bash
mvn install                                          # build and run all tests
mvn -pl schemora-core test -Dtest=SchemoraH2Test     # fast tests, no Docker needed
```

Project layout:

| Module | Purpose |
|---|---|
| `schemora-core` | The migration engine: plain Java 8 + JDBC, no dependencies |
| `schemora-spring-boot{2,3,4}-autoconfigure` | Spring Boot integration for each Boot generation |
| `schemora-spring-boot{2,3,4}-starter` | The single dependency applications add |
| `schemora-sample-boot{2,3}` | Example applications (never published) |
| `docs/` | Design notes and a detailed walkthrough ([how-it-works.md](docs/how-it-works.md)) |

## License

Schemora is licensed under the [Apache License 2.0](LICENSE).
