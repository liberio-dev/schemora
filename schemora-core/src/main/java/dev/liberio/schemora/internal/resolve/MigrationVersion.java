package dev.liberio.schemora.internal.resolve;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A migration version local to one service, ordered like Flyway: {@code 1 < 1.1 < 1.2 < 2 < 10}.
 * Underscores are accepted as separators ({@code V1_1__x.sql} is version 1.1). {@code 1} and {@code 1.0} are equal.
 */
public final class MigrationVersion implements Comparable<MigrationVersion> {

    private final List<BigInteger> parts;
    private final String text;

    private MigrationVersion(List<BigInteger> parts, String text) {
        this.parts = parts;
        this.text = text;
    }

    public static MigrationVersion parse(String raw) {
        if (raw == null || raw.isEmpty()) {
            throw new IllegalArgumentException("Version is empty");
        }
        String normalized = raw.replace('_', '.');
        String[] tokens = normalized.split("\\.", -1);
        List<BigInteger> parts = new ArrayList<BigInteger>(tokens.length);
        for (String token : tokens) {
            if (token.isEmpty() || !isDigits(token)) {
                throw new IllegalArgumentException("Invalid version '" + raw
                        + "': use numbers separated by '.' or '_', for example 1, 1.1 or 2_3");
            }
            parts.add(new BigInteger(token));
        }
        return new MigrationVersion(Collections.unmodifiableList(parts), normalized);
    }

    private static boolean isDigits(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    @Override
    public int compareTo(MigrationVersion other) {
        int n = Math.max(parts.size(), other.parts.size());
        for (int i = 0; i < n; i++) {
            BigInteger a = i < parts.size() ? parts.get(i) : BigInteger.ZERO;
            BigInteger b = i < other.parts.size() ? other.parts.get(i) : BigInteger.ZERO;
            int c = a.compareTo(b);
            if (c != 0) {
                return c;
            }
        }
        return 0;
    }

    public boolean isNewerThan(MigrationVersion other) {
        return compareTo(other) > 0;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof MigrationVersion && compareTo((MigrationVersion) o) == 0;
    }

    @Override
    public int hashCode() {
        int end = parts.size();
        while (end > 1 && parts.get(end - 1).signum() == 0) {
            end--;
        }
        return parts.subList(0, end).hashCode();
    }

    /** The version as written in the file name (with '_' turned into '.'). */
    @Override
    public String toString() {
        return text;
    }
}
