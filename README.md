# Liberio Schemora

**Schema migrations for services that share a database.**

Flyway and Liquibase assume one application owns the whole schema and keeps one list of versions. When several
independently deployed services use the same relational database (common while splitting a monolith), that breaks:

- two teams both ship a `V5`, and the versions collide;
- a service refuses to start because the history contains another service's migrations;
- many pods start at once, and a pod killed mid-migration leaves a lock that blocks everyone;
- nobody can see in one place who changed the schema and when.

Schemora keeps **one shared history table where every row records which service it belongs to**. Each service
reads and validates only its own rows, so version numbers never need to be coordinated and one service never
blocks another. The same library and configuration also work for a service that has a database to itself.

> **Status:** pre-release (`0.1.0-SNAPSHOT`), not yet on Maven Central.

---

## Features

- **Service-aware history.** A migration's identity is *(service, version)*. `orders` and `billing` can both have a
  `V5`.
- **Flyway-compatible files.** `V1__create_orders.sql`, `R__orders_view.sql` in `db/migration`, so switching needs
  no file changes.
- **Takes over Flyway history.** On a service's first run, its rows are imported from `flyway_schema_history`
  (even a table shared by several services), so nothing runs twice.
- **No stuck locks.** Uses the database's own session lock (PostgreSQL advisory lock, SQL Server
  `sp_getapplock`, MySQL `GET_LOCK`), which the database releases automatically if a pod dies.
- **Safe failures.** On PostgreSQL and SQL Server a failed migration is rolled back completely. On MySQL/MariaDB a
  failure blocks only the service concerned.
- **Rolling deployments.** An older pod accepts migrations that a newer pod of the same service already applied.
- **One view.** `SELECT * FROM schemora_history` shows every service's changes, with time, pod and outcome.
- **Spring Boot starters** for Boot 2 (Java 8+) and Boot 3 (Java 17+). The core is plain Java 8 + JDBC with
  **zero runtime dependencies**.

## Quick start (Spring Boot)

**1. Add the starter** that matches your Spring Boot version:

```xml
<!-- Spring Boot 3.x, Java 17+ -->
<dependency>
    <groupId>dev.liberio</groupId>
    <artifactId>schemora-spring-boot3-starter</artifactId>
    <version>0.1.0</version>
</dependency>

<!-- Spring Boot 2.5 – 2.7, Java 8+ -->
<dependency>
    <groupId>dev.liberio</groupId>
    <artifactId>schemora-spring-boot2-starter</artifactId>
    <version>0.1.0</version>
</dependency>
```

Java 17+ applications still on Spring Boot 2.7 use the Boot 2 starter.

**2. Name the service** in `application.yml`:

```yaml
schemora:
  service-name: orders
```

**3. Put migrations** in `src/main/resources/db/migration`, exactly as with Flyway:

```
db/migration/
├── V1__create_orders.sql
├── V5__add_status.sql
└── R__orders_summary_view.sql
```

That's it. On startup Schemora migrates before JPA/Hibernate, `JdbcTemplate` and other database users start:

```
Schemora: service 'orders' has 2 pending migration(s) on PostgreSQL.
Schemora: applied V1__create_orders.sql (7 ms)
Schemora: applied V5__add_status.sql (2 ms)
Schemora: service 'orders' applied 2 migration(s), now at version 5.
```

The `billing` service using the same database does the same with `service-name: billing`. The teams never need to
coordinate version numbers.

## Configuration

| Property | Default | Description |
|---|---|---|
| `schemora.service-name` | *(required)* | Permanent name of this service: lowercase letters, digits, `-`, `_`. It is part of every history row's key, so renaming it makes Schemora treat the service as new. |
| `schemora.enabled` | `true` | Turn Schemora off. |
| `schemora.locations` | `classpath:db/migration` | Where migration files are. Also `filesystem:/path`. Sub-folders are scanned. |
| `schemora.mode` | `migrate` | `validate` changes nothing and fails startup if anything is pending. |
| `schemora.out-of-order` | `false` | Allow a migration lower than this service's highest applied version (hotfix `V5.1` after `V6`). |
| `schemora.lock-timeout` | `10m` | How long to wait for another pod that is migrating. |
| `schemora.history.schema` | current schema | Schema (MySQL: database) of the history table. **Must be the same in every service.** |
| `schemora.history.table` | `schemora_history` | Name of the history table. **Must be the same in every service.** |
| `schemora.flyway-import.enabled` | `true` | Import this service's rows from Flyway's history on its first run. |
| `schemora.flyway-import.table` | `flyway_schema_history` | Flyway table to import from. |
| `schemora.flyway-import.schema` | current schema | Its schema. |
| `schemora.baseline.version` | – | For an existing database without history: "everything up to this version already exists". |
| `schemora.baseline.description` | `Baseline` | Stored with the baseline row. |
| `schemora.disable-spring-flyway` | `true` | Switch off Spring Boot's own Flyway auto-configuration, so the two never both migrate. |
| `schemora.targets.<name>.data-source` | – | Bean name of an additional `DataSource` this service migrates. |
| `schemora.targets.<name>.locations` | – | Migration folder for that database. |

## Migration files

| File | Meaning |
|---|---|
| `V5__add_status.sql` | Versioned: runs once. Versions are compared numerically: `1 < 1.1 < 2 < 10`. `V5_1__x.sql` is version 5.1. |
| `R__orders_view.sql` | Repeatable: runs after the versioned ones, and again whenever its content changes. |

Versions only need to be unique **within one service**. Editing a file that was already applied stops that service
(only that one) at startup; put changes in a new migration instead.

PostgreSQL function bodies (`$$ ... $$`), SQL Server `GO` batches (procedures, triggers and views written as in
SSMS) and MySQL `DELIMITER //` blocks are supported. Statements that cannot run in a transaction (PostgreSQL
`CREATE INDEX CONCURRENTLY`, SQL Server `ALTER DATABASE`, ...) are detected and run without one.

## The history table

```sql
SELECT service_name, version, script, status, installed_on, host FROM schemora_history ORDER BY id;
```
```
 service_name | version | script                 | status  | installed_on        | host
--------------+---------+------------------------+---------+---------------------+---------------
 orders       | 1       | V1__create_orders.sql  | SUCCESS | 2026-12-02 10:00:01 | orders-7f9c-x2
 orders       | 5       | V5__add_status.sql     | SUCCESS | 2026-12-02 10:00:01 | orders-7f9c-x2
 billing      | 1       | V1__create_invoices.sql| SUCCESS | 2026-12-02 10:03:12 | billing-5d2a-k8
 billing      | 5       | V5__add_tax.sql        | SUCCESS | 2026-12-02 10:03:12 | billing-5d2a-k8
```

It is created automatically. `host` is the pod name (`HOSTNAME`), and `installed_on` comes from the database clock.
Inject the `Schemora` bean and call `history()` to read it from code.

## Switching from Flyway

1. Replace the Flyway dependency with the Schemora starter (or keep Flyway: Schemora switches Spring Boot's Flyway
   auto-configuration off and logs a warning).
2. Set `schemora.service-name`.
3. Deploy. On its first start the service takes over its rows from `flyway_schema_history` and runs nothing twice:

```
Schemora: taking over 12 migration(s) of service 'orders' from Flyway table flyway_schema_history
          (the Flyway table is not modified).
```

How rows are matched:

- **The Flyway table belongs to this service only:** everything is imported, including Flyway baselines.
- **One Flyway table shared by several services:** a row belongs to this service if its version, file name **and
  checksum** match one of the service's files. Rows of other services are left alone, and each service takes its
  own rows when it switches. If a row matches by version and name but not by checksum, Schemora **stops and
  explains** rather than guessing.

The Flyway table is never changed. Drop it yourself once every service has switched. Services still on plain Flyway
keep working, but their changes only appear in `schemora_history` after they switch.

**A database without any history** (created by hand or by Hibernate): set `schemora.baseline.version` to the
version the database already matches. Migrations up to it are recorded as existing, not run. Only use this for
existing databases: on an empty one it would skip creating tables.

## When a migration fails

| Database | What happens | What to do |
|---|---|---|
| PostgreSQL, SQL Server | The migration and its history row are one transaction: everything is rolled back and nothing is recorded. | Fix the file and restart. |
| MySQL / MariaDB | DDL commits immediately, so earlier statements stay applied. A `FAILED` row is recorded and **only this service** is blocked. | Fix the database by hand, then call `repair()` (it removes this service's `FAILED` rows) and restart. |

`repair()` also updates stored checksums after a deliberate, harmless edit of an applied file (a comment, say). It
only ever touches the calling service's rows:

```java
@Autowired Schemora schemora;
...
schemora.repair();
```

There is deliberately **no `clean` command**: in a shared database it would drop other services' tables.

## Without Spring

Add `schemora-core` and call it yourself:

```java
MigrateResult result = Schemora.builder()
        .dataSource(dataSource)
        .serviceName("orders")
        .build()
        .migrate();
```

The builder offers the same options as the properties above. A service with several databases creates one
`Schemora` per `DataSource`.

## Supported platforms

| | Supported |
|---|---|
| Java | 8+ (core and Boot 2 starter), 17+ (Boot 3 starter) |
| Spring Boot | 2.5 – 2.7 (tested on 2.7), 3.x (tested on 3.5) |
| Databases | PostgreSQL 10+, SQL Server 2016+ / Azure SQL Database, MySQL 8+, MariaDB 10.5+, H2 (for tests) |

Each combination is tested against real databases (Testcontainers) on a real Java 8 and Java 17/21 JVM.

## Known limits

- **One lock per database.** Services migrate one after another, which keeps them from altering tables at the same
  moment. Startup waits are short because migrations are rare.
- **PgBouncer in transaction-pooling mode** breaks session locks. Give Schemora a direct connection.
- **MySQL / MariaDB cannot roll back DDL**, so a failed migration may be half-applied (see above). History
  timestamps on MySQL use `TIMESTAMP`, valid until 2038.
- **H2** locking only works within one JVM. Use H2 for tests only.
- **Not supported yet:** Java-based migrations, placeholders, callbacks, undo migrations, Spring Boot 4, Oracle.
- **SQL Server:** `GO n` (repeat a batch) and `sqlcmd` variables (`$(name)`) are not supported.
- **Several `DataSource` beans:** the main one must be the only one or `@Primary`. Others are added with
  `schemora.targets`.
- **Renaming a service** makes it a new service. Keep `service-name` stable.

## Building from source

Requires JDK 21 (each module still targets Java 8 or 17) and Docker for the database tests.

```bash
mvn install                                   # build and run all tests
mvn -pl schemora-core test -Dtest=SchemoraH2Test   # fast tests, no Docker
```

## Testing a staging build in your project

Every push to the `staging` (or `prod`) branch builds a Maven repository bundle. Download it from the GitHub Actions
run (**Artifacts** section, or `gh run download <run-id>`), unzip it to e.g. `~/schemora-repo`, and add to your
project's `pom.xml`:

```xml
<repositories>
    <repository>
        <id>schemora-staging</id>
        <url>file://${user.home}/schemora-repo</url>
        <snapshots><enabled>true</enabled></snapshots>
    </repository>
</repositories>
```

Then use the starter with version `0.1.0-SNAPSHOT`.

## License

[Apache License 2.0](LICENSE)
