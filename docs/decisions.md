# Schemora: Decision Log

Every decision that is made gets recorded here, with the reason. Newest entries at the bottom of each section.
Status: **Decided**, **Proposed** (awaiting Tabish), **Open**.

## Product decisions (from the Project Brief)

| ID | Decision | Status | Reason |
|---|---|---|---|
| D1 | No global version numbers across services. | Decided | A shared sequence forces cross-team coordination. |
| D2 | Exactly one history table for versioning; no table per service. | Decided | One database-wide view, no table sprawl. |
| D3 | Migration identity is (service name, migration name). | Decided | Uniqueness only has to hold within one service. |
| D4 | Same library and config for shared DB and DB-per-service. | Decided | No mode switching when architecture changes. |
| D5 | Loosely coupled: each service has only its own config; no central server. | Decided | Must work as a plain Maven dependency. |
| D6 | Cross-service dependencies not in Release 1. | Decided | Keep the first release small. |
| D7 | Own lightweight executor instead of wrapping Flyway's engine. | Proposed | Flyway's history table needs versions unique table-wide, conflicting with D1/D2. |
| D8 | Separate shared ownership registry table. | Proposed | Ownership claims must be visible to every service. |

## Build / project-structure decisions

| ID | Decision | Status | Reason |
|---|---|---|---|
| B1 | Parent `dev.liberio:schemora-parent:0.1.0-SNAPSHOT`, `packaging pom`, 5 modules as in Brief §7. | Decided (Brief §7) | Skeleton found on 2026-12-02 was IntelliJ's single-module default, so it was rebuilt to match §7. |
| B2 | Default `maven.compiler.release=8` in parent; Boot 3 autoconfigure and starter override to `17`. | Decided (Brief §7) | `release` (not `source`/`target`) also blocks use of newer JDK APIs such as `List.of()`. |
| B3 | Build must run on JDK 21+; enforced by `maven-enforcer-plugin`. | Decided | `release 8` needs a JDK 9+ compiler and Boot 3 needs 17+. Without the rule, a Java 8 `JAVA_HOME` gives confusing errors. |
| B4 | Spring Boot BOM imported **per autoconfigure module** (2.7.18 / 3.5.15), not in the parent. | Decided | Two Boot generations cannot share one parent BOM. A dependency's `dependencyManagement` never reaches users, so this does not force a version on them. |
| B5 | `spring-boot-autoconfigure` is `optional` in autoconfigure modules; starters depend only on their autoconfigure module for now. | Decided (Brief §7) | The user brings their own Spring Boot. Whether starters should also pull `spring-boot-starter-jdbc` is decided in solution design. |
| B6 | Plugin versions pinned in parent `pluginManagement`. | Decided | Reproducible builds; Central publishing later needs predictable plugin behaviour. |

## Release 1 scope

| ID | Decision | Status | Reason |
|---|---|---|---|
| S1 | Release 1 features: **F1** DB versioning (shared DB *and* DB-per-service), **F2** permissions (table ownership), **F3** rollback. | Decided (2026-12-02) | Tabish's focus for the first release. |
| S3 | **F2 Permissions is out of the initial release** (moved to a later release). Release 1 = F1 versioning + Spring Boot starters + release prep. | Decided (2026-12-06) | Tabish: ship versioning first. |
| S2 | F3 rollback: scope and trigger to be decided later. Recommended: auto-undo on failure + own-service undo scripts in R1, cross-service rollback in R2. | Open | Deferred by Tabish; F1 first. |

## F1: DB versioning (design: [design-f1-versioning.md](design-f1-versioning.md))

Approved by Tabish on 2026-12-02 by asking to implement the F1 design as recommended. D7 (own executor) is decided as part of it.

| ID | Decision |
|---|---|
| V1 | Service name is a required setting (`serviceName` / `schemora.service-name`). |
| V2 | One history table `schemora_history`, unique (service_name, version). |
| V3 | Table in the connection's default schema, overridable; must be identical in every service. Timestamps from the DB clock. |
| V4 | R1 file types: versioned `V__` and repeatable `R__` SQL. Java migrations, placeholders, callbacks later. |
| V5 | Out-of-order within one service: off by default, opt-in. |
| V6 | Lock: database session lock (PostgreSQL advisory lock), released automatically if a pod dies. |
| V7 | Lock scope: one per history table (i.e. per database) in R1. |
| V8 | Flyway import: automatic on first start, match by version + script + checksum. (Implementation: later step.) |
| V9 | Baseline supported. (Implementation: later step.) |
| V10 | Schemora changes its own tables only in backward-compatible ways. |
| V11 | Several datasources per service: one Schemora run per datasource. |
| V12 | Own SQL statement splitter per dialect. |
| V13 | No `clean` command, by design. |
| V14 | Repair for own service only (trigger decided with rollback). |
| V15 | Modes: `migrate` (default) and `validate`. |
| V16 | H2 supported for tests (in-JVM lock); other unsupported DBs give a clear error. |
| V17 | Lock wait timeout configurable; waiting is logged periodically. |
| V18 | Default location `classpath:db/migration`. |
| V19 | Service name lowercased, pattern `[a-z0-9][a-z0-9_-]*`. |
| V20 | On a DB with transactional DDL (PostgreSQL), a failed migration is fully rolled back and **no** history row is written, so a restart simply retries (same as Flyway). On DBs without it (MySQL, H2), a FAILED row is written and blocks only that service until repaired. |

## Open questions (Brief §8)

Recorded as each one is decided.
