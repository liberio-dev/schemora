package dev.liberio.schemora.internal.resolve;

import dev.liberio.schemora.SchemoraException;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Finds {@code .sql} files below a location, recursively.
 * <ul>
 *   <li>{@code classpath:db/migration} (or just {@code db/migration}): directories and JAR files on the class path,
 *       including Spring Boot executable JARs</li>
 *   <li>{@code filesystem:/some/dir}: a directory on disk</li>
 * </ul>
 */
public final class ResourceScanner {

    private static final String CLASSPATH = "classpath:";
    private static final String FILESYSTEM = "filesystem:";

    private ResourceScanner() {
    }

    /** A file found by the scanner. */
    public static final class Resource {
        private final String fileName;
        private final String description;
        private final String content;

        Resource(String fileName, String description, String content) {
            this.fileName = fileName;
            this.description = description;
            this.content = content;
        }

        public String getFileName() {
            return fileName;
        }

        /** Human-readable origin, e.g. {@code classpath:db/migration/V1__x.sql}. */
        public String getDescription() {
            return description;
        }

        public String getContent() {
            return content;
        }
    }

    public static List<Resource> scan(String location, ClassLoader classLoader) {
        try {
            if (location.startsWith(FILESYSTEM)) {
                String path = location.substring(FILESYSTEM.length());
                List<Resource> out = new ArrayList<Resource>();
                File dir = new File(path);
                if (dir.isDirectory()) {
                    scanDirectory(dir, location, out);
                }
                return out;
            }
            String path = location.startsWith(CLASSPATH) ? location.substring(CLASSPATH.length()) : location;
            return scanClasspath(trimSlashes(path), classLoader);
        } catch (IOException e) {
            throw new SchemoraException("Could not read migrations from '" + location + "': " + e.getMessage(), e);
        }
    }

    private static List<Resource> scanClasspath(String path, ClassLoader classLoader) throws IOException {
        List<Resource> out = new ArrayList<Resource>();
        Enumeration<URL> urls = classLoader.getResources(path);
        while (urls.hasMoreElements()) {
            URL url = urls.nextElement();
            String origin = CLASSPATH + path;
            if ("file".equals(url.getProtocol())) {
                scanDirectory(toFile(url), origin, out);
            } else {
                URLConnection connection = url.openConnection();
                if (connection instanceof JarURLConnection) {
                    scanJar((JarURLConnection) connection, origin, out);
                } else {
                    throw new IOException("Unsupported class path URL " + url
                            + ". Use a 'filesystem:' location or the Spring Boot starter instead.");
                }
            }
        }
        return out;
    }

    private static void scanDirectory(File dir, String origin, List<Resource> out) throws IOException {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            if (file.isDirectory()) {
                scanDirectory(file, origin + "/" + file.getName(), out);
            } else if (file.getName().endsWith(".sql")) {
                try (InputStream in = new java.io.FileInputStream(file)) {
                    out.add(new Resource(file.getName(), origin + "/" + file.getName(), read(in)));
                }
            }
        }
    }

    private static void scanJar(JarURLConnection connection, String origin, List<Resource> out) throws IOException {
        // Do not close the JarFile: with caching enabled it is shared with the class loader.
        JarFile jar = connection.getJarFile();
        String entryName = connection.getEntryName();
        String prefix = entryName == null || entryName.isEmpty() ? "" : trimSlashes(entryName) + "/";
        Enumeration<JarEntry> entries = jar.entries();
        while (entries.hasMoreElements()) {
            JarEntry entry = entries.nextElement();
            String name = entry.getName();
            if (entry.isDirectory() || !name.startsWith(prefix) || !name.endsWith(".sql")) {
                continue;
            }
            String fileName = name.substring(name.lastIndexOf('/') + 1);
            try (InputStream in = jar.getInputStream(entry)) {
                out.add(new Resource(fileName, origin + "/" + name.substring(prefix.length()), read(in)));
            }
        }
    }

    private static File toFile(URL url) throws IOException {
        try {
            return new File(url.toURI());
        } catch (URISyntaxException | IllegalArgumentException e) {
            return new File(URLDecoder.decode(url.getPath(), "UTF-8"));
        }
    }

    private static String read(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = in.read(chunk)) != -1) {
            buffer.write(chunk, 0, n);
        }
        return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String trimSlashes(String path) {
        String p = path;
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        while (p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }
}
