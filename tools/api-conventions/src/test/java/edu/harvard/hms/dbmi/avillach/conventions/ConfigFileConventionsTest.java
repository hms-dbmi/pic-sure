package edu.harvard.hms.dbmi.avillach.conventions;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Applies the configuration file rules to this repository. It reads the files git tracks under the reactor
 * root, so it needs no compiled classes and runs apart from {@link ApiConventionsTest}.
 */
class ConfigFileConventionsTest {

    @Test
    void secretsManagerUrlsHaveNoAutoReconnect() {
        Path root = Path.of(System.getProperty("reactor.root"));
        List<String> configFiles = TrackedFiles.list(root, ConfigFileRules::isConfigFile);
        assertFalse(
            configFiles.isEmpty(),
            () -> "secretsmanager-urls-have-no-autoreconnect found no tracked configuration file under " + root.toAbsolutePath().normalize()
        );

        List<String> violations = TrackedFiles.check(root, configFiles, ConfigFileRules::secretsManagerUrlsHaveNoAutoReconnect);

        assertTrue(
            violations.isEmpty(),
            () -> "secretsmanager-urls-have-no-autoreconnect failed with " + violations.size() + " violation(s):\n  "
                + String.join("\n  ", violations)
        );
    }
}
