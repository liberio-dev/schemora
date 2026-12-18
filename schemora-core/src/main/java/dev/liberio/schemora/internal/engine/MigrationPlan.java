package dev.liberio.schemora.internal.engine;

import dev.liberio.schemora.internal.resolve.ResolvedMigration;

import java.util.Collections;
import java.util.List;

/** What a service must do now: migrations to apply, plus things worth telling the user. */
public final class MigrationPlan {

    private final List<ResolvedMigration> pending;
    private final List<String> warnings;
    private final List<String> infos;

    MigrationPlan(List<ResolvedMigration> pending, List<String> warnings, List<String> infos) {
        this.pending = Collections.unmodifiableList(pending);
        this.warnings = Collections.unmodifiableList(warnings);
        this.infos = Collections.unmodifiableList(infos);
    }

    /** In execution order: versioned first (by version), then repeatable. */
    public List<ResolvedMigration> getPending() {
        return pending;
    }

    public List<String> getWarnings() {
        return warnings;
    }

    public List<String> getInfos() {
        return infos;
    }
}
