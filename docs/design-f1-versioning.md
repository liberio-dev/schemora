# F1 Design: Service-aware DB versioning

**Status:** draft for discussion. Nothing here is final until recorded in [decisions.md](decisions.md).
Items marked **(decision Vn)** need Tabish's approval. My recommendation is given for each.

---

## 1. The problem in one picture

```
                 ONE shared database
     ┌──────────────────────────────────────────┐
     │  flyway_schema_history                    │
     │   V1 orders     V1 billing  ← collision! │
     │   V5 orders     V5 billing  ← collision! │
     └──────────────────────────────────────────┘
        ▲                ▲               ▲
     orders           billing          users
  "who is billing  "I don't know    "refuses to
   V5? FAIL"        orders' V5!"     start"
```

Flyway (and Liquibase) treat the history as **one list owned by one application**.
Today's workarounds (a history table per service, turning validation off, `outOfOrder`) each fix one symptom and create another: no single view, hidden errors, or table sprawl.

## 2. The core idea

> **One shared history table, but every row is stamped with the service that owns it.
> Each service reads and validates only its own rows.**

```
schemora_history
 service   version  description        status
 orders    1        create orders      SUCCESS
 orders    5        add status         SUCCESS
 billing   1        create invoices    SUCCESS
 billing   5        add tax            SUCCESS   ← no collision: (billing, 5) ≠ (orders, 5)
 users     3        add email index    FAILED    ← blocks only 'users'
```

From this one idea, most of the problems disappear on their own:

| Problem | Why it is solved |
|---|---|
| P1 version collisions | Uniqueness is (service, version). Each team controls its own numbers. |
| P2 blocked by others | A service never loads or validates other services' rows. |
| P7 single view | Everything is in one table: `SELECT * FROM schemora_history`. |
| P8 one failure blocks all (partly, for free) | A FAILED row blocks only its own service. |
| Shared DB vs own DB (A4) | With one service, the table just has one service name in it. Identical behaviour, no mode. |

What remains to design: who a service *is*, how the table looks, ordering rules, concurrency, getting started from Flyway, and Schemora's own upgrades.

---

## 2a. Supported database layouts (topologies)

Schemora must work for **every** way services and databases are combined, with the **same library and the same config keys** (D4). No "shared mode" switch exists.

```
T1  own DB                T2  shared DB                T3  shared DB, schema per service
┌────────┐               ┌──────────────────┐         ┌───────────────────────────────┐
│ orders │               │ orders  billing  │         │ schema orders │ schema billing │
│  DB    │               │ users   (tables) │         │               │                │
│history:│               │ history: orders, │         │ schema schemora: history       │
│ orders │               │  billing, users  │         │  (orders, billing rows)        │
└────────┘               └──────────────────┘         └───────────────────────────────┘
    ▲                       ▲     ▲     ▲                  ▲               ▲
  orders               orders billing users             orders          billing

T4  one service, several DBs (own DB + shared DB)       T5  moving out of a shared DB
┌────────┐   ┌──────────────────┐                       shared DB ──(service leaves)──► own DB
│ orders │   │ shared reporting │                       orders' rows are identifiable by
│  DB    │   │ DB (many svcs)   │                       service_name, so they can be moved
└────────┘   └──────────────────┘                       or baselined in the new DB
     ▲   orders   ▲
```

| ID | Layout | Real-world example | How Schemora handles it | R1? |
|---|---|---|---|---|
| T1 | **One service, its own DB** | Classic microservice | History holds one service name. Behaves exactly like Flyway. | ✅ |
| T2 | **Many services, one DB, one schema** | Monolith being split; cost-saving shared DB | All services write to one `schemora_history`, each sees only its own rows. | ✅ |
| T3 | **Many services, one DB, a schema per service** | PostgreSQL `orders.*`, `billing.*` | History lives in **one agreed schema** (see V3); each service's migrations target its own schema. | ✅ |
| T4 | **One service, several DBs** | Own DB + a shared reporting/legacy DB | One Schemora run **per datasource**, each with its own migration folder and its own lock (see V11). | ✅ (decision V11) |
| T5 | **Service moves from shared DB to its own DB** | End of monolith split | Baseline in the new DB at the current version; its rows in the old DB stay as history. A helper to copy rows comes later. | Documented; tooling later |
| T6 | **One service, many identical tenant schemas/DBs** | Schema-per-tenant SaaS | Same migrations applied to N targets. | ❌ later |

**Why one design covers T1–T4:** the history is always keyed by (service, version). Whether the table contains one service or twenty changes nothing in the logic. Only *where the table lives* (V3) and *how many datasources a service has* (V11) vary, and both are plain configuration.

---

## 3. Service identity

The service name is the most important value in the whole system: it is part of every row's key.

**(decision V1) Where does the service name come from?**

| Option | Pros | Cons |
|---|---|---|
| A. Required `schemora.service-name` | Explicit, never changes by accident. | One more line of config. |
| B. Default to `spring.application.name` | Zero config. | Teams rename apps casually (`orders` → `order-service`), which would silently orphan the history. |
| **C. Required, but suggest `spring.application.name` in the error message** ✅ | Explicit and still easy. | — |

**Rule:** the name is a permanent identifier, like a primary key. Renaming a service needs a deliberate step (later: a `rename` command). Allowed characters: lowercase letters, digits, `-`, `_`.

---

## 4. The history table

**(decision V2) Table name and columns.** This becomes permanent once published.

Recommended: `schemora_history`

| Column | Example | Purpose |
|---|---|---|
| `id` | 42 | Surrogate key, increases with each row → "what happened in which order" across the whole DB |
| `service_name` | `orders` | Owner of the migration |
| `version` | `5`, `5.1` | Local version (null for repeatable migrations) |
| `description` | `add status` | From the file name |
| `type` | `SQL`, `JAVA`, `BASELINE`, `IMPORTED` | What kind of entry |
| `script` | `V5__add_status.sql` | File name |
| `checksum` | `-1934991199` | Detects edits to already-applied files |
| `status` | `SUCCESS`, `FAILED` | Outcome |
| `installed_by` | `orders_app` | DB user |
| `installed_on` | timestamp | When |
| `execution_ms` | 312 | Duration |
| `host` | `orders-7f9c-x2` | Which pod ran it (great during incidents) |
| `schemora_version` | `0.1.0` | Which library version wrote the row |

Constraint: **unique (`service_name`, `version`)**, and for repeatable migrations unique (`service_name`, `script`). This is the database-level guarantee behind A1 and A5.

**(decision V3) Where does the table live?** In a shared DB every service must find the **same** table. This is the only setting services must agree on.
Recommended: default schema of the connection, overridable by `schemora.history.schema` / `schemora.history.table`. Documented as "must be identical in every service".
For T3 (schema per service) the docs recommend a dedicated schema such as `schemora`, so the history doesn't sit inside one team's schema.

**Timestamps** (`installed_on`) come from the **database clock**, not the pod's clock: pods on different machines have different clocks, and the history must show the true order.

---

## 5. Migration files and ordering (Flyway-compatible)

Same file format teams already use, so switching is painless:

```
src/main/resources/db/migration/
  V1__create_orders.sql          versioned: runs once, in order
  V1.1__add_index.sql
  V5__add_status.sql
  R__refresh_order_view.sql      repeatable: re-runs when its content changes
```

- Version numbers are **local to the service** (Q3). `V5` in `orders` and `V5` in `billing` are unrelated.
- Ordering inside a service follows Flyway's rules (1 < 1.1 < 2 < 10).
- Duplicate versions within one service → clear startup error (Q4), plus the DB unique constraint as a backstop.

**(decision V4) What is in R1?**

| Feature | Recommendation |
|---|---|
| Versioned SQL (`V`) | Yes |
| Repeatable SQL (`R`) | Yes. Common in Flyway projects, small extra work. |
| Java-based migrations | No, later. Few teams use them and they make SQL analysis (F2) impossible. |
| Placeholders `${...}` | Later |
| Callbacks (before/after hooks) | Later |

**(decision V5) Out-of-order inside one service.** Example: `orders` has applied V6, then a hotfix branch adds V5.1.

| Option | Recommendation |
|---|---|
| Refuse by default, allow with `schemora.out-of-order=true` (Flyway's behaviour) | ✅ Familiar, safe |
| Always allow | Hides mistakes |

---

## 6. Validation: only your own rows

At startup a service compares **its local files** with **its own rows** only:

| Situation | Meaning | Behaviour |
|---|---|---|
| Row exists, file exists, checksum equal | Already applied | Skip |
| File exists, no row | Pending | Apply |
| Row exists, file exists, **checksum differs** | Someone edited an applied file | Fail (option to repair later) |
| Row exists, **no local file**, version **higher** than local max | **Rolling deploy**: a newer pod of the same service already applied it | **Accept silently** ⚠️ see below |
| Row exists, no local file, version lower | File deleted | Warn |
| Own row is FAILED | Previous attempt failed | Stop this service with clear message; others unaffected |
| Rows of other services | Not ours | **Ignored completely** |

⚠️ **Rolling deployments matter.** During a rolling update, old and new pods of `orders` run at the same time. The new pod applies V6; the old pod restarts and sees V6, which it doesn't have. Flyway fails here by default. Schemora must accept "future" versions of its own service, otherwise rolling deploys crash-loop.

---

## 7. Concurrency: many pods, many services, one moment

**(decision V6) What kind of lock?**

| Option | How | Stuck-lock risk |
|---|---|---|
| A. Lock row in a table | `UPDATE lock SET owner=...` | A killed pod leaves the lock held → needs timeouts/heartbeats, the source of P3's "stuck locks" |
| **B. Database session lock** ✅ | PostgreSQL `pg_advisory_lock`, MySQL `GET_LOCK` | **None**: the DB releases it automatically when the pod's connection dies |

Option B removes the stuck-lock problem entirely rather than managing it.
Known limit: connection poolers in *transaction* mode (PgBouncer) break session locks → Schemora uses its own dedicated connection for the lock; documented.

**(decision V7) Lock scope.**

| Option | Effect |
|---|---|
| **One lock per database** ✅ (R1) | Services migrate one after another. Simple and safe: no two services alter the same table at the same moment. Startup waits are short because migrations are rare. |
| One lock per service | Services migrate in parallel. Faster, but needs a second, global lock for setup steps; better as a later improvement. |

Safety net beyond the lock: the unique (service, version) constraint means even a logic bug cannot record a migration twice.

---

## 8. Coming from Flyway (A3)

**(decision V8) Import of existing Flyway history.**

The clever part: in a shared DB, one `flyway_schema_history` may contain rows from **several** services, with no service column. Schemora can still tell which rows are "mine":

> A Flyway row belongs to this service if **its version, script name and checksum match one of this service's local files.**

```
flyway_schema_history           orders' local files       imported for orders?
 V1  create_orders   cs=111       V1__create_orders  111     ✅
 V1  create_invoices cs=222       (none)                     ❌ belongs to someone else
 V5  add_status      cs=333       V5__add_status     333     ✅
```

- Runs automatically on first start of a service (no `orders` rows yet + Flyway table exists), logged clearly. Rows marked `type = IMPORTED`.
- Requires computing checksums **exactly like Flyway** does, so they can be compared. We replicate Flyway's algorithm.
- Teams that used the "one Flyway table per service" workaround point Schemora at it: `schemora.flyway.import-table=orders_flyway_history`.
- The Flyway table is never modified or deleted. Teams drop it themselves when every service has moved.

**Coexistence:** services still on plain Flyway keep working untouched. Limit: their migrations don't appear in `schemora_history` until they switch.

**Baseline:** a service adopting Schemora on a database that already has its tables but no history at all can declare "everything up to V7 already exists" (`schemora.baseline-version=7`), like Flyway's baseline.

---

## 9. Transactions and failure

- Each migration runs in its own transaction where the DB supports transactional DDL (PostgreSQL). If it fails, it is undone and a FAILED row is recorded.
- On MySQL, DDL commits immediately; a failure can leave partial changes. Schemora records which file failed and stops that service with a clear message. (Rollback design is deferred, see F3.)

---

## 10. Schemora's own upgrades

Schemora's tables will change in future releases (new columns etc.). Services in one DB will run **different Schemora versions** at the same time.
Rule: Schemora upgrades its own tables only in **backward-compatible** ways (add nullable columns, never rename/drop), and records its own metadata version. An old Schemora must keep working against a table upgraded by a newer one.

---

## 10a. Things the first draft was missing

| ID | Gap | Why it matters | Recommendation |
|---|---|---|---|
| V11 | **Several datasources per service** (T4) | A service with its own DB *and* a shared DB needs two independent runs. | Core API runs per datasource. Spring adapter R1: the primary `DataSource` automatically, plus optional extra named targets (`schemora.targets.<name>.*`), each with its own migration folder. |
| V12 | **Splitting SQL files into statements** | Because we run migrations ourselves (D7), we must split a file into statements correctly: `;` inside strings, comments, PostgreSQL `$$ ... $$` function bodies, MySQL `DELIMITER`. MySQL JDBC also refuses multi-statement strings by default. F2's table analysis needs individual statements anyway. | Own small SQL splitter per dialect, heavily tested. This is the **biggest hidden piece of work in F1**. |
| V13 | **No `clean` command** | Flyway's `clean` drops every object in the schema. In a shared DB that **wipes other services' tables**. | Schemora deliberately has no `clean`. Documented as a safety feature. |
| V14 | **Repair** | After a FAILED migration (especially on MySQL), the team fixes the DB by hand and then needs to clear the FAILED row, or accept an intended checksum change. | Minimal `repair` for **own service only**: remove own FAILED rows, realign own checksums. Exact trigger decided with the rollback design. |
| V15 | **Run modes** | Some deployments must never alter the DB at startup (only verify), e.g. a read-only replica or a DBA-controlled prod. | `schemora.enabled` (on/off) and `schemora.mode = migrate` (default) or `validate` (check only, fail if pending). |
| V16 | **Test databases (H2 etc.)** | Many teams run tests on H2 or HSQLDB. Without a session lock function, Schemora would fail there. | R1: H2 supported in a "single process" mode (in-JVM lock, no advisory lock), documented as test-only. Other DBs: clear "unsupported database" error. |
| V17 | **Lock waiting visibility** | A pod waiting on the lock looks "hung". | Configurable max wait (default e.g. 10 min), log every 30 s "waiting for lock held by <host/service>". |
| V18 | **Migration file location** | Teams keep files in `db/migration` (Flyway default). | `schemora.locations`, default `classpath:db/migration`, so Flyway projects switch with zero file moves. |
| V19 | **Service name case and format** | `Orders` vs `orders` would become two services. | Lowercased, validated pattern `[a-z0-9_-]+`, clear error otherwise. |

---

## 11. Startup flow (F1 only)

Runs once **per target datasource** (V11); for most services that is exactly once.

```
0. enabled? which mode (migrate / validate)?                       (V15)
1. validate config (service name format, files unique, files parse) (V19, Q4, V12)
2. open dedicated connection, take DB lock (wait, log holder)       (V6, V7, V17)
3. create schemora_history if missing / upgrade it compatibly       (V10)
4. no rows for this service?  → import from Flyway or baseline      (V8, V9)
5. read this service's rows; compare with local files               (§6)
6. mode=migrate: apply pending in order, one transaction each,
   record each row with DB time | mode=validate: fail if pending
7. release lock, close connection
```

---

## 12. Is this really unsolved?

Honest positioning for the README:
- Flyway/Liquibase **can** be bent to run in a shared DB (separate history tables, relaxed validation, `outOfOrder`, Liquibase contexts), but each workaround loses something: a single view, safety checks or simplicity.
- To our knowledge no mainstream tool makes **"service" a first-class concept** of the history, with per-service validation, Flyway import that untangles a shared history, and table ownership (F2) on top. That is Schemora's pitch.
- We should do a short competitor check before the README to keep this claim accurate.

---

## 13. Decisions for F1 (summary)

| ID | Decision | Recommendation |
|---|---|---|
| V1 | Service name source | Required `schemora.service-name` |
| V2 | History table name + columns | `schemora_history`, columns as §4 |
| V3 | Table location | Connection's default schema, overridable, must be identical everywhere |
| V4 | File types in R1 | `V` and `R` SQL files; Java/placeholders/callbacks later |
| V5 | Out-of-order within a service | Off by default, opt-in |
| V6 | Lock type | DB session lock (advisory / GET_LOCK) |
| V7 | Lock scope | One per database |
| V8 | Flyway import | Automatic on first start, match by version+script+checksum |
| V9 | Baseline | Supported via `schemora.baseline-version` |
| V10 | Self-upgrade rule | Backward-compatible changes only |
| V11 | Several datasources per service (T4) | Primary DataSource automatic + optional named extra targets |
| V12 | SQL statement splitting | Own splitter per dialect, heavily tested |
| V13 | `clean` command | Deliberately not provided (would wipe other services) |
| V14 | Repair | Own-service-only repair; trigger decided with rollback design |
| V15 | Run modes | `enabled` + `mode = migrate / validate` |
| V16 | Test databases | H2 in single-process mode, test-only |
| V17 | Lock waiting | Max wait configurable, log the lock holder periodically |
| V18 | File location | `schemora.locations`, default `classpath:db/migration` |
| V19 | Service name format | Lowercase `[a-z0-9_-]+`, validated |

Layouts supported in R1: **T1, T2, T3, T4**. T5 documented, T6 later (§2a).
