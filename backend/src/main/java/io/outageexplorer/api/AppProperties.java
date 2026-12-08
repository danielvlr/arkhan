package io.outageexplorer.api;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Everything configurable about the service. Bound from application.yml and the environment. */
@ConfigurationProperties(prefix = "app")
public record AppProperties(String dataDir, Auth auth, Query query, Monitoring monitoring) {

    public record Monitoring(String metricsToken, int staleAfterDays) {}

    public record Auth(String tokenSecret, Duration tokenTtl, List<SeedUser> users) {}

    /** A seeded account. The password is hashed at startup and the plain value is not kept. */
    public record SeedUser(String username, String password, String role) {}

    public record Query(int maxRows, int timeoutSeconds, String memoryLimit, int threads, int maxSqlLength,
            int maxPageSize) {}
}
