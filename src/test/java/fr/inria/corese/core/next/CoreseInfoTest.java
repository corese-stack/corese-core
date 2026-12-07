package fr.inria.corese.core.next;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class CoreseInfoTest {

    @Test
    void getVersionMatchesBuildMetadata() {
        String version = CoreseInfo.getVersion();
        assertFalse(version.isBlank());
        assertNotEquals("unknown", version);
        String expected = System.getProperty("corese.expectedVersion");
        if (expected != null && !expected.isBlank()) {
            assertEquals(expected, version);
        }
    }
}
