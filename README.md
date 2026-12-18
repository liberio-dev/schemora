<p align="center">
  <img src="docs/assets/banner.svg" alt="Schemora: schema migrations for services that share a database" width="100%">
</p>

<p align="center">
  <a href="https://github.com/liberio-dev/schemora/actions/workflows/ci.yml"><img src="https://github.com/liberio-dev/schemora/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
  <img src="https://img.shields.io/badge/Java-8%2B-blue" alt="Java 8+">
  <img src="https://img.shields.io/badge/Spring%20Boot-2.5%20%7C%203%20%7C%204-brightgreen" alt="Spring Boot 2.5 | 3 | 4">
  <img src="https://img.shields.io/badge/databases-PostgreSQL%20%7C%20SQL%20Server%20%7C%20MySQL%20%7C%20MariaDB-informational" alt="Databases">
  <img src="https://img.shields.io/badge/License-Apache%202.0-blue" alt="Apache 2.0">
</p>

<p align="center">
  <a href="#-quick-start"><b>Quick start</b></a> ·
  <a href="#-features"><b>Features</b></a> ·
  <a href="#-how-it-works"><b>How it works</b></a> ·
  <a href="#%EF%B8%8F-configuration"><b>Configuration</b></a> ·
  <a href="#-guides"><b>Guides</b></a> ·
  <a href="#-faq"><b>FAQ</b></a>
</p>

---

**Schemora** versions your database schema the way Flyway does, with plain SQL files such as
`V1__create_orders.sql`. Unlike Flyway, it is built for **several independently deployed services that share one
relational database**. Every service keeps its own migration history, so teams never coordinate version numbers and
one team's deploy can never stop another team's service from starting.

It works just as well for a service with a database of its own, so you can adopt it before, during and after splitting
a monolith.

> [!NOTE]
> Schemora is in pre-release (`0.1.0-SNAPSHOT`) and not yet on Maven Central. See [Installation](#-installation).

## 🤔 Why Schemora

Flyway and Liquibase assume **one application owns the whole schema** and keeps **one list of versions**. When several
services share a database, that assumption causes real incidents:

| Situation | 😟 One shared Flyway history | ✅ Schemora |
|---|---|---|
| `orders` and `billing` both ship a `V5` | Version collision; teams reserve numbers in a spreadsheet | Both are valid: a migration is identified by *(service, version)* |
| `orders` restarts and sees `billing`'s migrations | Validation fails, `orders` refuses to start | Each service validates only its own rows |
| 20 pods start, one is killed mid-migration | A leftover lock row blocks every deploy | The database releases its session lock automatically |
| "Who changed the schema last night?" | Dig through several repositories | One query on `schemora_history`: service, file, time, pod, database user |
| The application is compromised (SQL injection) | The app's user may `DROP TABLE` | Migrations run as a separate user; the app's user cannot change the schema |

## ✨ Features

<table>
<tr>
<td width="50%" valign="top">

### 🧩 Built for shared databases
- **Service-aware history:** one table, every row tagged with its service
- **Independent versions:** `orders V5` and `billing V5` coexist
- **Isolation:** a problem blocks only its own service
- **One audit view** of every change by every service

</td>
<td width="50%" valign="top">

### 🛡️ Safe by default
- **Transactional** on PostgreSQL and SQL Server: a failure rolls back completely
- **No stuck locks:** session locks are freed when a pod dies
- **Tamper detection:** edited migrations are caught at startup
- **No `clean` command**, deliberately

</td>
</tr>
<tr>
<td width="50%" valign="top">

### 🔐 Secure
- **Separate migration credentials:** the app's database user cannot alter or drop tables
- Passwords are **never logged**
- `installed_by` records **who** applied each change

</td>
<td width="50%" valign="top">

### 🚀 Easy to adopt
- **Flyway-compatible** file names, folder and checksums
- **Automatic takeover** of existing Flyway history
- **Baseline** for databases created by hand or Hibernate
- **Spring Boot 2, 3 and 4** starters with IDE auto-completion

</td>
</tr>
</table>

## 🧠 How it works

Every service writes to **one shared history table**, but reads, validates and repairs **only its own rows**:

```mermaid
flowchart LR
    subgraph DB["🗄️ Shared database"]
        H[("schemora_history<br/>orders V1, V5<br/>billing V1, V5<br/>customers V1 … V12")]
        T1[(orders tables)]
        T2[(billing tables)]
        T3[(customer tables)]
    end
    S1["📦 orders service"] -->|"only 'orders' rows"| H
    S2["📦 billing service"] -->|"only 'billing' rows"| H
    S3["📦 customers service"] -->|"only 'customers' rows"| H
    S1 -.-> T1
    S2 -.-> T2
    S3 -.-> T3
```

<details>
<summary><b>🔍 What happens when a service starts</b> (click to expand)</summary>
<br>

```mermaid
flowchart TD
    A([Service starts]) --> EN{schemora.enabled?}
    EN -- missing --> ENX[/Startup fails:<br/>set true or false/]
    EN -- false --> OFF([Schemora off,<br/>app starts])
    EN -- true --> B[Read migration files<br/>from db/migration]
    B --> C{Mode?}
    C -- validate --> V[Compare files with this<br/>service's rows, change nothing]
    V --> V1{Anything pending<br/>or changed?}
    V1 -- yes --> VX[/Startup fails with<br/>a clear message/]
    V1 -- no --> OK
    C -- migrate --> L[Take the database lock<br/>one migrator at a time]
    L --> HT[Create schemora_history<br/>if it does not exist]
    HT --> F{First run of<br/>this service?}
    F -- yes --> FI[Import Flyway history<br/>or record baseline]
    F -- no --> P
    FI --> P[Compare files with<br/>this service's rows only]
    P --> P1{Applied file changed<br/>or missing?}
    P1 -- yes --> X[/Only this service stops,<br/>others unaffected/]
    P1 -- no --> R[Apply pending migrations<br/>in version order]
    R --> U[Release the lock]
    U --> OK([JPA, JdbcTemplate and<br/>the rest of the app start])
```

</details>

<details>
<summary><b>🔒 Many pods starting at once</b> (click to expand)</summary>
<br>

The lock is the database's own session lock (PostgreSQL advisory lock, SQL Server `sp_getapplock`, MySQL
`GET_LOCK`). It belongs to the connection, so if a pod is killed mid-migration, the database frees the lock
immediately: there is no lock row to clean up by hand.

```mermaid
sequenceDiagram
    participant A as orders pod 1
    participant B as orders pod 2
    participant C as billing pod 1
    participant DB as Database
    A->>DB: take lock ✅
    B->>DB: take lock ⏳ waits
    C->>DB: take lock ⏳ waits
    A->>DB: apply orders V6, record it
    A->>DB: release lock
    B->>DB: lock ✅, orders is up to date, nothing to do
    B->>DB: release lock
    C->>DB: lock ✅, apply billing V9
    C->>DB: release lock
    Note over A,DB: If a pod dies while holding the lock,<br/>its connection closes and the database frees the lock.
```

</details>

## 🚀 Quick start

**1. Add the starter** for your Spring Boot version.

```mermaid
flowchart LR
    Q{Spring Boot<br/>version?} -->|4.x| B4["schemora-spring-boot4-starter<br/>Java 17+"]
    Q -->|3.x| B3["schemora-spring-boot3-starter<br/>Java 17+"]
    Q -->|2.5 – 2.7| B2["schemora-spring-boot2-starter<br/>Java 8+"]
    Q -->|no Spring| C["schemora-core<br/>Java 8+"]
```

```xml
<dependency>
    <groupId>dev.liberio</groupId>
    <artifactId>schemora-spring-boot4-starter</artifactId>
    <version>0.1.0-SNAPSHOT</version>
</dependency>
```

**2. Turn Schemora on and name the service:** both settings are required.

<table>
<tr><th>application.yml</th><th>application.properties</th></tr>
<tr>
<td>

```yaml
schemora:
  enabled: true
  service-name: orders
```

</td>
<td>

```properties
schemora.enabled=true
schemora.service-name=orders
```

</td>
</tr>
</table>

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

> [!TIP]
> A `billing` service using the same database does exactly the same with `service-name: billing`. The two teams never
> need to agree on version numbers.

## 📥 Installation

Until Schemora is on Maven Central, use one of these:

<details>
<summary><b>Option A: build it locally</b> (JDK 21 and Maven)</summary>
<br>

```bash
git clone https://github.com/liberio-dev/schemora.git
cd schemora
mvn install -DskipTests       # installs 0.1.0-SNAPSHOT into ~/.m2
```

</details>

<details>
<summary><b>Option B: use a CI build</b></summary>
<br>

Every push to `staging` or `prod` produces a Maven repository bundle. Download it from the GitHub Actions run
(**Artifacts**, or `gh run download <run-id>`), unzip it to e.g. `~/schemora-repo`, and add it to your project:

```xml
<repositories>
    <repository>
        <id>schemora-staging</id>
        <url>file://${user.home}/schemora-repo</url>
        <snapshots><enabled>true</enabled></snapshots>
    </repository>
</repositories>
```

</details>

## ⚙️ Configuration

All properties live under `schemora.*`, and IDEs such as IntelliJ IDEA auto-complete them with descriptions.
Two properties are required: `enabled` and `service-name`.

> [!IMPORTANT]
> `schemora.service-name` is **permanent**: it is part of every history row's key, so renaming it makes Schemora
> treat the service as new. `schemora.history.*` must be **identical in every service** that shares a database.

<details open>
<summary><b>Essentials</b></summary>

| Property | Default | Description |
|---|---|---|
| `schemora.enabled` | *required* | `true` runs migrations on startup, `false` turns Schemora off. There is no default: startup fails if it is missing, so adding the dependency never runs migrations by accident. |
| `schemora.service-name` | *required* | Name of this service: lowercase letters, digits, `-` and `_`. |
| `schemora.locations` | `classpath:db/migration` | Where migration files are. Also `filesystem:/path`. Sub-folders are scanned. |
| `schemora.mode` | `migrate` | `validate` changes nothing and fails startup if anything is pending. |

</details>

<details>
<summary><b>Security: separate migration credentials</b></summary>

| Property | Default | Description |
|---|---|---|
| `schemora.user` | – | Database user that runs migrations instead of the application's. |
| `schemora.password` | – | Password of `schemora.user`. Never logged. |
| `schemora.url` | `spring.datasource.url` | JDBC URL of the separate migration connection. |

</details>

<details>
<summary><b>Behaviour</b></summary>

| Property | Default | Description |
|---|---|---|
| `schemora.out-of-order` | `false` | Allow a migration lower than this service's highest applied version (a hotfix `V5.1` after `V6`). |
| `schemora.lock-timeout` | `10m` | How long to wait for another pod that is migrating. |
| `schemora.disable-spring-flyway` | `true` | Switch off Spring Boot's own Flyway auto-configuration, so the two never both migrate. |

</details>

<details>
<summary><b>History table</b></summary>

| Property | Default | Description |
|---|---|---|
| `schemora.history.schema` | current schema | Schema (MySQL: database) of the history table. |
| `schemora.history.table` | `schemora_history` | Name of the history table. |

</details>

<details>
<summary><b>Flyway import and baseline</b></summary>

| Property | Default | Description |
|---|---|---|
| `schemora.flyway-import.enabled` | `true` | Import this service's rows from Flyway's history on its first run. |
| `schemora.flyway-import.table` | `flyway_schema_history` | Flyway table to import from. |
| `schemora.flyway-import.schema` | current schema | Schema of the Flyway table. |
| `schemora.baseline.version` | – | For an existing database without history: "everything up to this version already exists". |
| `schemora.baseline.description` | `Baseline` | Description stored with the baseline row. |

</details>

<details>
<summary><b>Additional databases</b></summary>

| Property | Default | Description |
|---|---|---|
| `schemora.targets.<name>.data-source` | – | Bean name of an additional `DataSource` this service migrates. |
| `schemora.targets.<name>.locations` | – | Migration folder for that database. |

</details>

## 📚 Guides

<details>
<summary><b>📝 Writing migrations</b></summary>
<br>

| File name | Kind | Behaviour |
|---|---|---|
| `V5__add_status.sql` | Versioned | Runs once, in version order. Versions compare numerically: `1 < 1.1 < 2 < 10`. `V5_1__fix.sql` is version 5.1. |
| `R__orders_view.sql` | Repeatable | Runs after all versioned migrations, and again whenever its content changes. Ideal for views and functions. |

- Versions only need to be unique **within one service**.
- Database-specific syntax works as in your usual tools: PostgreSQL `$$ ... $$` bodies, SQL Server `GO` batches
  (procedures, triggers and views written as in SSMS), MySQL `DELIMITER //` blocks.
- Statements that cannot run in a transaction (PostgreSQL `CREATE INDEX CONCURRENTLY`, SQL Server `ALTER DATABASE`,
  ...) are detected and run without one.

```mermaid
stateDiagram-v2
    direction LR
    [*] --> Pending: file added
    Pending --> Applied: migration succeeds
    Pending --> Failed: error on MySQL / MariaDB
    Pending --> Pending: error on PostgreSQL / SQL Server<br/>rolled back, nothing recorded
    Failed --> Pending: fix database, call repair()
    Applied --> Blocked: file edited afterwards
    Blocked --> Applied: restore file, or repair() for a harmless edit
```

</details>

<details>
<summary><b>🔐 Separate credentials for migrations</b> (recommended for production)</summary>
<br>

By default Schemora migrates through the application's own connection, so the application's database user must be
allowed to create, alter and drop tables. If the application is ever compromised, the attacker gets those rights
too. Give migrations a user of their own:

```mermaid
flowchart LR
    subgraph App["Your service"]
        S[Schemora<br/>at startup]
        A[Application code<br/>all day]
    end
    S -->|"migrator: CREATE · ALTER · DROP"| DB[(Database)]
    A -->|"app: SELECT · INSERT · UPDATE · DELETE"| DB
```

```yaml
spring:
  datasource:
    username: app                       # can only read and write data
    password: ${APP_DB_PASSWORD}

schemora:
  enabled: true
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

> ❗ **Important: the database enforces the protection, not Schemora.** Schemora only decides which user connects. Set up the
> permissions once, as an administrator.

For PostgreSQL:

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

</details>

<details>
<summary><b>🔁 Switching from Flyway</b></summary>
<br>

```mermaid
flowchart LR
    A[Service on Flyway] --> B[Swap dependency<br/>for the starter]
    B --> C[Set schemora.service-name]
    C --> D[Deploy]
    D --> E[First start: rows imported<br/>from flyway_schema_history]
    E --> F[Nothing runs twice ✅]
```

1. Replace the Flyway dependency with the Schemora starter. You may also keep Flyway on the class path: Schemora
   switches off Spring Boot's Flyway auto-configuration and logs a warning.
2. Set `schemora.enabled=true` and `schemora.service-name`.
3. Deploy. On first start the service takes over its rows and runs nothing twice:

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

</details>

<details>
<summary><b>🏗️ Adopting Schemora on an existing database</b></summary>
<br>

For a database that already has a service's tables but no migration history (created by hand or by Hibernate), tell
Schemora which version the database already matches:

```yaml
schemora:
  enabled: true
  service-name: orders
  baseline:
    version: 3          # V1..V3 already exist: record them, do not run them
```

Migrations up to that version are recorded as already applied; later ones run normally.

> ⚠️ **Warning:** use a baseline only for existing databases. On an empty database it would skip creating tables.

</details>

<details>
<summary><b>🗂️ Several databases in one service</b></summary>
<br>

The main `DataSource` (the only one, or the `@Primary` one) is migrated from `schemora.locations`. Add other
databases as named targets:

```yaml
schemora:
  enabled: true
  service-name: orders
  targets:
    reporting:
      data-source: reportingDataSource   # bean name
      locations: classpath:db/reporting
```

</details>

<details>
<summary><b>✅ Validating instead of migrating</b></summary>
<br>

Where schema changes are applied by a separate step, such as a deployment job, let application pods only check:

```yaml
schemora:
  mode: validate
```

In `validate` mode Schemora changes nothing, takes no lock, and fails startup if a migration is pending or an applied
file was changed.

</details>

<details>
<summary><b>💥 When a migration fails</b></summary>
<br>

| Database | What happens | What to do |
|---|---|---|
| PostgreSQL, SQL Server | The migration and its history row are one transaction: everything is rolled back and nothing is recorded. | Fix the file and restart. |
| MySQL, MariaDB | DDL commits immediately, so earlier statements stay applied. A `FAILED` row is recorded and **only this service** is blocked. | Fix the database by hand, call `repair()` to remove this service's `FAILED` rows, and restart. |

```java
@Autowired
Schemora schemora;

schemora.repair();   // only ever touches this service's rows
```

</details>

<details>
<summary><b>✏️ Editing a migration that already ran</b></summary>
<br>

Schemora stores a checksum of every applied file, calculated exactly like Flyway's. **Any** change to the text of an
applied file stops that service at startup, including whitespace, indentation and comments. Only line endings
(CRLF/LF) and a byte-order mark are ignored.

| The change... | Do this |
|---|---|
| matters (a new column, a renamed table) | Restore the original file from version control and put the change in a **new** migration. |
| is harmless (a comment, formatting) | Call `schemora.repair()` once to accept the new checksum. |

> 💡 **Tip:** exclude `db/migration` from your IDE's automatic code formatting, so applied files are never reformatted by
> accident.

</details>

<details>
<summary><b>☕ Using Schemora without Spring</b></summary>
<br>

Add `schemora-core` and call it directly:

```java
MigrateResult result = Schemora.builder()
        .dataSource(dataSource)              // or .dataSource(jdbcUrl, user, password)
        .serviceName("orders")
        .build()
        .migrate();
```

The builder supports every option in the configuration reference. A service with several databases creates one
`Schemora` instance per database.

</details>

## 📊 The history table

Schemora creates `schemora_history` automatically. One query shows every change by every service:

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

> [!CAUTION]
> There is deliberately **no `clean` command**: in a shared database it would drop other services' tables.

## 🧪 Supported platforms

| | Supported |
|---|---|
| ☕ Java | 8+ for `schemora-core` and the Boot 2 starter; 17+ for the Boot 3 and Boot 4 starters |
| 🍃 Spring Boot | 2.5 – 2.7, 3.x, 4.x |
| 🗄️ Databases | PostgreSQL 10+, SQL Server 2016+ / Azure SQL Database, MySQL 8+, MariaDB 10.5+, H2 (tests only) |

The core engine is tested against real PostgreSQL, SQL Server, MySQL and MariaDB databases (Testcontainers). The
Spring Boot 2 and 3 starters are additionally tested with sample applications on real databases; the Spring Boot 4
starter is currently tested on Spring Boot 4.2 with H2.

<details>
<summary><b>⚠️ Known limitations</b></summary>
<br>

- **One lock per database.** Services migrate one after another so they never alter tables at the same moment.
  Startup waits are short because migrations are rare.
- **PgBouncer in transaction-pooling mode** breaks session locks. Give Schemora a direct or session-pooled
  connection.
- **MySQL / MariaDB cannot roll back DDL,** so a failed migration may be partly applied. History timestamps on MySQL
  use `TIMESTAMP`, valid until 2038.
- **H2** locking only works within one JVM. Use H2 for tests only.
- **SQL Server:** `GO n` (repeat a batch) and `sqlcmd` variables (`$(name)`) are not supported.
- **Not supported yet:** Java-based migrations, placeholders, callbacks, undo migrations, Oracle.
- **Renaming a service** makes it a new service. Keep `service-name` stable.

</details>

## ❓ FAQ

<details>
<summary><b>Can I use Schemora when my service has its own database?</b></summary>
<br>
Yes. The configuration is identical; the history simply contains one service.
</details>

<details>
<summary><b>Do I need to change my Flyway migration files?</b></summary>
<br>
No. File names, folder and checksums are compatible, and existing Flyway history is imported automatically.
</details>

<details>
<summary><b>What if two pods of the same service start at the same time?</b></summary>
<br>
One migrates while the other waits for the lock (up to <code>schemora.lock-timeout</code>), then finds nothing left
to do.
</details>

<details>
<summary><b>Can one service see or break another service's migrations?</b></summary>
<br>
No. A service validates and repairs only its own rows, and a failure blocks only the service it belongs to.
</details>

<details>
<summary><b>Does Schemora protect against someone running <code>DROP TABLE</code> by hand?</b></summary>
<br>
No tool can. Use database permissions (see the separate credentials guide) and backups with point-in-time recovery.
</details>

## 🛠️ Building from source

Requires JDK 21 (modules still target Java 8 or 17) and Docker for the database tests.

```bash
mvn install                                          # build and run all tests
mvn -pl schemora-core test -Dtest=SchemoraH2Test     # fast tests, no Docker needed
```

<details>
<summary><b>Project layout</b></summary>
<br>

| Module | Purpose |
|---|---|
| `schemora-core` | The migration engine: plain Java 8 + JDBC, no dependencies |
| `schemora-spring-boot{2,3,4}-autoconfigure` | Spring Boot integration for each Boot generation |
| `schemora-spring-boot{2,3,4}-starter` | The single dependency applications add |
| `schemora-sample-boot{2,3}` | Example applications (never published) |
| `docs/` | Design notes and a detailed walkthrough ([how-it-works.md](docs/how-it-works.md)) |

</details>

## 📄 License

Schemora is licensed under the [Apache License 2.0](LICENSE).
