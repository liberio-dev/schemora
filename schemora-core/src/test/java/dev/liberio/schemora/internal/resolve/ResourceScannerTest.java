package dev.liberio.schemora.internal.resolve;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileOutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

class ResourceScannerTest {

    @Test
    void scansFilesystemRecursively(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("sub"));
        Files.write(dir.resolve("V1__a.sql"), "SELECT 1".getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("sub/V2__b.sql"), "SELECT 2".getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("notes.txt"), "x".getBytes(StandardCharsets.UTF_8));

        List<ResourceScanner.Resource> found = ResourceScanner.scan("filesystem:" + dir, getClass().getClassLoader());

        assertThat(found).extracting(ResourceScanner.Resource::getFileName)
                .containsExactlyInAnyOrder("V1__a.sql", "V2__b.sql");
    }

    @Test
    void missingDirectoryYieldsNothing() {
        assertThat(ResourceScanner.scan("filesystem:/does/not/exist", getClass().getClassLoader())).isEmpty();
        assertThat(ResourceScanner.scan("classpath:does/not/exist", getClass().getClassLoader())).isEmpty();
    }

    @Test
    void scansClasspathDirectory() {
        List<ResourceScanner.Resource> found =
                ResourceScanner.scan("classpath:scanner-test", getClass().getClassLoader());
        assertThat(found).extracting(ResourceScanner.Resource::getFileName).containsExactly("V1__from_classpath.sql");
        assertThat(found.get(0).getContent()).contains("SELECT 42");
    }

    @Test
    void scansInsideJarFiles(@TempDir Path dir) throws Exception {
        File jar = dir.resolve("migrations.jar").toFile();
        try (JarOutputStream out = new JarOutputStream(new FileOutputStream(jar))) {
            out.putNextEntry(new JarEntry("db/"));
            out.putNextEntry(new JarEntry("db/migration/"));
            out.putNextEntry(new JarEntry("db/migration/V1__in_jar.sql"));
            out.write("SELECT 1".getBytes(StandardCharsets.UTF_8));
            out.putNextEntry(new JarEntry("db/migration/nested/R__view.sql"));
            out.write("SELECT 2".getBytes(StandardCharsets.UTF_8));
            out.putNextEntry(new JarEntry("db/other/V9__not_mine.sql"));
            out.write("SELECT 9".getBytes(StandardCharsets.UTF_8));
        }
        try (URLClassLoader loader = new URLClassLoader(new URL[]{jar.toURI().toURL()}, null)) {
            List<ResourceScanner.Resource> found = ResourceScanner.scan("classpath:db/migration", loader);
            assertThat(found).extracting(ResourceScanner.Resource::getFileName)
                    .containsExactlyInAnyOrder("V1__in_jar.sql", "R__view.sql");
        }
    }
}
