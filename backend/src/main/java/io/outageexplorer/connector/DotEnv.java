package io.outageexplorer.connector;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Minimal .env reader so the key does not have to be exported by hand on every shell.
 * Real environment variables always win over the file.
 */
public final class DotEnv {

    private DotEnv() {}

    /** Environment merged with the first .env found in {@code dir} or its parent (the repo root). */
    public static Map<String, String> load(Path dir, Map<String, String> environment) {
        Map<String, String> merged = new HashMap<>();
        Path absolute = dir.toAbsolutePath().normalize();
        for (Path candidate : new Path[] {absolute, absolute.getParent()}) {
            if (candidate != null && Files.isRegularFile(candidate.resolve(".env"))) {
                merged.putAll(parse(candidate.resolve(".env")));
                break;
            }
        }
        merged.putAll(environment);
        return merged;
    }

    static Map<String, String> parse(Path file) {
        Map<String, String> values = new HashMap<>();
        try {
            for (String line : Files.readAllLines(file)) {
                String trimmed = line.trim();
                int eq = trimmed.indexOf('=');
                if (trimmed.isEmpty() || trimmed.startsWith("#") || eq <= 0) {
                    continue;
                }
                String value = trimmed.substring(eq + 1).trim();
                if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
                        || value.startsWith("'") && value.endsWith("'"))) {
                    value = value.substring(1, value.length() - 1);
                }
                if (!value.isEmpty()) {
                    values.put(trimmed.substring(0, eq).trim(), value);
                }
            }
        } catch (IOException e) {
            throw new ConnectorConfig.ConfigException("Cannot read " + file + ": " + e.getMessage());
        }
        return values;
    }
}
