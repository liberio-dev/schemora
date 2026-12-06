package dev.liberio.schemora.internal.resolve;

import dev.liberio.schemora.SchemoraException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/** Turns this service's migration locations into a sorted, validated list of migrations. */
public final class MigrationResolver {

    private static final Logger LOG = Logger.getLogger("dev.liberio.schemora");

    private MigrationResolver() {
    }

    /**
     * @return versioned migrations in version order, followed by repeatable migrations in name order
     * @throws SchemoraException on malformed names or duplicate versions within this service
     */
    public static List<ResolvedMigration> resolve(List<String> locations, ClassLoader classLoader) {
        List<ResolvedMigration> versioned = new ArrayList<ResolvedMigration>();
        List<ResolvedMigration> repeatable = new ArrayList<ResolvedMigration>();
        Map<MigrationVersion, ResolvedMigration> byVersion = new HashMap<MigrationVersion, ResolvedMigration>();
        Map<String, ResolvedMigration> byScript = new HashMap<String, ResolvedMigration>();
        List<String> problems = new ArrayList<String>();

        for (String location : locations) {
            List<ResourceScanner.Resource> resources = ResourceScanner.scan(location, classLoader);
            if (resources.isEmpty()) {
                LOG.warning("Schemora: no migration files found in '" + location + "'.");
            }
            for (ResourceScanner.Resource resource : resources) {
                MigrationFileName name = MigrationFileName.parse(resource.getFileName());
                if (name == null) {
                    LOG.fine("Schemora: ignoring " + resource.getDescription() + " (not a V__ or R__ migration).");
                    continue;
                }
                ResolvedMigration migration = new ResolvedMigration(name.getVersion(), name.getDescription(),
                        resource.getFileName(), resource.getDescription(), resource.getContent());
                ResolvedMigration sameScript = byScript.put(migration.getScript(), migration);
                if (sameScript != null) {
                    problems.add("file name " + migration.getScript() + " exists twice: "
                            + sameScript.getLocation() + " and " + migration.getLocation());
                    continue;
                }
                if (name.isRepeatable()) {
                    repeatable.add(migration);
                } else {
                    ResolvedMigration clash = byVersion.put(name.getVersion(), migration);
                    if (clash != null) {
                        problems.add("version " + name.getVersion() + " is used twice: " + clash.getLocation()
                                + " and " + migration.getLocation());
                    } else {
                        versioned.add(migration);
                    }
                }
            }
        }

        if (!problems.isEmpty()) {
            StringBuilder sb = new StringBuilder("Duplicate migrations within this service:");
            for (String p : problems) {
                sb.append("\n  - ").append(p);
            }
            sb.append("\nVersions only need to be unique within one service; rename one of the files.");
            throw new SchemoraException(sb.toString());
        }

        Collections.sort(versioned, new Comparator<ResolvedMigration>() {
            @Override
            public int compare(ResolvedMigration a, ResolvedMigration b) {
                return a.getVersion().compareTo(b.getVersion());
            }
        });
        Collections.sort(repeatable, new Comparator<ResolvedMigration>() {
            @Override
            public int compare(ResolvedMigration a, ResolvedMigration b) {
                return a.getScript().compareTo(b.getScript());
            }
        });
        List<ResolvedMigration> all = new ArrayList<ResolvedMigration>(versioned);
        all.addAll(repeatable);
        return all;
    }
}
