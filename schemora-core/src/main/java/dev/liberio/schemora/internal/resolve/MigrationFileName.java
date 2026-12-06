package dev.liberio.schemora.internal.resolve;

import dev.liberio.schemora.SchemoraException;

/**
 * Parses Flyway-style migration file names:
 * <ul>
 *   <li>{@code V5__add_status.sql}: versioned, runs once</li>
 *   <li>{@code R__refresh_view.sql}: repeatable, re-runs when its content changes</li>
 * </ul>
 */
public final class MigrationFileName {

    static final String SEPARATOR = "__";
    static final String SUFFIX = ".sql";

    private final MigrationVersion version;
    private final String description;

    private MigrationFileName(MigrationVersion version, String description) {
        this.version = version;
        this.description = description;
    }

    /**
     * @return the parsed name, or {@code null} if the file is not a migration at all (other prefix or suffix)
     * @throws SchemoraException if the file looks like a migration ({@code V...sql}) but is malformed, because
     *                           silently skipping it would mean silently not running a migration
     */
    public static MigrationFileName parse(String fileName) {
        if (!fileName.endsWith(SUFFIX)) {
            return null;
        }
        String base = fileName.substring(0, fileName.length() - SUFFIX.length());
        if (base.startsWith("R" + SEPARATOR)) {
            String description = base.substring(3);
            if (description.isEmpty()) {
                throw malformed(fileName, "a repeatable migration needs a description, e.g. R__refresh_view.sql");
            }
            return new MigrationFileName(null, toDescription(description));
        }
        if (!base.startsWith("V")) {
            return null;
        }
        int sep = base.indexOf(SEPARATOR);
        if (sep < 0) {
            throw malformed(fileName, "missing '__' between version and description, e.g. V5__add_status.sql");
        }
        String versionText = base.substring(1, sep);
        String description = base.substring(sep + SEPARATOR.length());
        if (versionText.isEmpty()) {
            throw malformed(fileName, "missing version after 'V', e.g. V5__add_status.sql");
        }
        if (description.isEmpty()) {
            throw malformed(fileName, "missing description after '__', e.g. V5__add_status.sql");
        }
        MigrationVersion version;
        try {
            version = MigrationVersion.parse(versionText);
        } catch (IllegalArgumentException e) {
            throw malformed(fileName, e.getMessage());
        }
        return new MigrationFileName(version, toDescription(description));
    }

    private static String toDescription(String raw) {
        return raw.replace('_', ' ');
    }

    private static SchemoraException malformed(String fileName, String reason) {
        return new SchemoraException("Invalid migration file name '" + fileName + "': " + reason);
    }

    /** {@code null} for repeatable migrations. */
    public MigrationVersion getVersion() {
        return version;
    }

    public String getDescription() {
        return description;
    }

    public boolean isRepeatable() {
        return version == null;
    }
}
