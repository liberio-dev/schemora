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

## Open questions (Brief §8)

Recorded as each one is decided.
