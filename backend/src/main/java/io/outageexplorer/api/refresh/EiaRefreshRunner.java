package io.outageexplorer.api.refresh;

import io.outageexplorer.api.query.QueryEngine;
import io.outageexplorer.connector.Connector;
import io.outageexplorer.connector.ConnectorConfig;
import io.outageexplorer.connector.RunReport;
import io.outageexplorer.model.ModelBuilder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** The real thing: the Part 1 connector and the Part 2 model builder, pointed at the service's data directory. */
@Component
public class EiaRefreshRunner implements RefreshRunner {

    private static final List<String> SETTINGS = List.of("EIA_API_KEY", "EIA_BASE_URL", "EIA_PAGE_SIZE",
            "EIA_MAX_ATTEMPTS", "EIA_BASE_BACKOFF_MS", "EIA_MIN_REQUEST_INTERVAL_MS", "EIA_REQUEST_TIMEOUT_S",
            "EIA_LOOKBACK_DAYS", "EIA_MAX_REJECT_RATIO", "EIA_PARALLELISM", "EIA_RUN_TIMEOUT_S",
            "KAFKA_BOOTSTRAP_SERVERS", "KAFKA_TOPIC_PREFIX");

    private final Environment environment;
    private final QueryEngine engine;

    public EiaRefreshRunner(Environment environment, QueryEngine engine) {
        this.environment = environment;
        this.engine = engine;
    }

    @Override
    public RunReport load(Connector.Mode mode) {
        // Read at refresh time, not at startup: the service can serve existing data without an EIA
        // key, and only a refresh fails (with a clear message) when the key is missing.
        Map<String, String> settings = new HashMap<>();
        for (String name : SETTINGS) {
            String value = environment.getProperty(name);
            if (value != null && !value.isBlank()) {
                settings.put(name, value);
            }
        }
        settings.put("OUTAGE_DATA_DIR", engine.dataDir().toString());
        return new Connector(ConnectorConfig.fromEnv(settings)).run(mode);
    }

    @Override
    public ModelBuilder.ModelReport buildModel() {
        return new ModelBuilder(engine.dataDir()).build();
    }
}
