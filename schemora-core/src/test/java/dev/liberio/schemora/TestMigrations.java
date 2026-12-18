package dev.liberio.schemora;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Writes migration folders for tests: {@code folder(root, "orders", "V1__create.sql", "CREATE ...", ...)}. */
final class TestMigrations {

    private TestMigrations() {
    }

    /** Creates (or adds to) {@code root/name} and returns a {@code filesystem:} location for it. */
    static String folder(Path root, String name, String... fileNameAndSql) {
        try {
            Path dir = root.resolve(name);
            Files.createDirectories(dir);
            for (int i = 0; i < fileNameAndSql.length; i += 2) {
                Files.write(dir.resolve(fileNameAndSql[i]), fileNameAndSql[i + 1].getBytes(StandardCharsets.UTF_8));
            }
            return "filesystem:" + dir.toAbsolutePath();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
