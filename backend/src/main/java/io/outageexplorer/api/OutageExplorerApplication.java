package io.outageexplorer.api;

import io.outageexplorer.connector.DotEnv;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class OutageExplorerApplication {

    public static void main(String[] args) {
        // Spring does not read .env files. Values found there become lowest-precedence defaults,
        // so a real environment variable or a command-line argument always wins.
        Map<String, Object> defaults = new HashMap<>(DotEnv.load(Path.of(""), Map.of()));
        new SpringApplicationBuilder(OutageExplorerApplication.class).properties(defaults).run(args);
    }
}
