package io.outageexplorer.connector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DotEnvTest {

    @TempDir
    Path root;

    @Test
    void readsDotEnvFromParentAndLetsRealEnvironmentWin() throws Exception {
        Files.writeString(root.resolve(".env"), "# comment\nEIA_API_KEY=\"from-file\"\nEIA_PAGE_SIZE=100\nEMPTY=\n");
        Path backend = Files.createDirectory(root.resolve("backend"));

        Map<String, String> env = DotEnv.load(backend, Map.of("EIA_PAGE_SIZE", "200"));

        assertThat(env).containsEntry("EIA_API_KEY", "from-file").containsEntry("EIA_PAGE_SIZE", "200")
                .doesNotContainKey("EMPTY");
    }

    @Test
    void missingKeyIsAConfigurationErrorAndToStringHidesTheKey() {
        assertThatThrownBy(() -> ConnectorConfig.fromEnv(Map.of()))
                .isInstanceOf(ConnectorConfig.ConfigException.class).hasMessageContaining("EIA_API_KEY");
        assertThat(ConnectorConfig.fromEnv(Map.of("EIA_API_KEY", "s3cret")).toString()).doesNotContain("s3cret");
    }
}
