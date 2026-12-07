package io.outageexplorer.api.refresh;

import io.outageexplorer.connector.Connector;
import io.outageexplorer.connector.RunReport;
import io.outageexplorer.model.ModelBuilder;

/**
 * The work a refresh does, behind an interface so tests can run a refresh without calling EIA.
 */
public interface RefreshRunner {

    /** Extracts from EIA into the raw store. */
    RunReport load(Connector.Mode mode);

    /** Rebuilds the model from the raw store. */
    ModelBuilder.ModelReport buildModel();
}
