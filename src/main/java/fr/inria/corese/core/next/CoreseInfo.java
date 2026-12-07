package fr.inria.corese.core.next;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/**
 * Provides build metadata for the Corese library.
 */
public final class CoreseInfo {

    private static final String VERSION_RESOURCE = "/fr/inria/corese/core/next/corese-version.properties";
    private static final String UNKNOWN_VERSION = "unknown";
    private static final String VERSION = loadVersion();

    private CoreseInfo() {
    }

    /**
     * Returns the current Corese library version.
     *
     * @return the Corese version string, or {@code "unknown"} if the version metadata is unavailable.
     */
    public static String getVersion() {
        return VERSION;
    }

    private static String loadVersion() {
        try (InputStream stream = CoreseInfo.class.getResourceAsStream(VERSION_RESOURCE)) {
            if (stream == null) {
                return UNKNOWN_VERSION;
            }
            Properties properties = new Properties();
            properties.load(stream);
            String version = properties.getProperty("version", UNKNOWN_VERSION).trim();
            return version.isEmpty() ? UNKNOWN_VERSION : version;
        } catch (IOException e) {
            return UNKNOWN_VERSION;
        }
    }
}
