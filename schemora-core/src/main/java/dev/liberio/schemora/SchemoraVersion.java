package dev.liberio.schemora;

import java.io.InputStream;
import java.util.Properties;

/** Version of the Schemora library, recorded in every history row. */
final class SchemoraVersion {

    private static final String VERSION = load();

    private SchemoraVersion() {
    }

    static String get() {
        return VERSION;
    }

    private static String load() {
        try (InputStream in = SchemoraVersion.class.getResourceAsStream("schemora.properties")) {
            if (in == null) {
                return "unknown";
            }
            Properties p = new Properties();
            p.load(in);
            return p.getProperty("version", "unknown");
        } catch (Exception e) {
            return "unknown";
        }
    }
}
