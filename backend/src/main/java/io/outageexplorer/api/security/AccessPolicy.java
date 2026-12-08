package io.outageexplorer.api.security;

import io.outageexplorer.api.catalog.DatasetDef;
import io.outageexplorer.api.catalog.Sensitivity;
import io.outageexplorer.api.error.ApiException;
import io.outageexplorer.api.monitoring.AppMetrics;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Every authorization decision in the product.
 *
 * <p>Catalog, data preview, SQL and refresh all ask this class, and the query sandboxes are
 * built from it, so a rule changed here changes everywhere at once. The rule for data is about
 * what a dataset contains, not which dataset it is: a role may read a dataset when it is
 * cleared for that dataset's {@link Sensitivity}. A new dataset is therefore covered the moment
 * it is classified in the catalog, with no code change.
 */
@Component
public class AccessPolicy {

    private static final Logger log = LoggerFactory.getLogger(AccessPolicy.class);

    private static final Map<Role, Set<Sensitivity>> READABLE = Map.of(
            Role.VIEWER, Set.of(Sensitivity.NATIONAL),
            Role.ANALYST, Set.of(Sensitivity.NATIONAL, Sensitivity.DETAIL),
            Role.ADMIN, Set.of(Sensitivity.NATIONAL, Sensitivity.DETAIL));

    private static final Set<Role> MAY_REFRESH = Set.of(Role.ADMIN);

    private final AppMetrics metrics;

    public AccessPolicy(AppMetrics metrics) {
        this.metrics = metrics;
    }

    public boolean canRead(Role role, DatasetDef dataset) {
        return READABLE.getOrDefault(role, Set.of()).contains(dataset.sensitivity());
    }

    public boolean canRefresh(Role role) {
        return MAY_REFRESH.contains(role);
    }

    /** Throws 403 unless the user may read the dataset. Call before touching any data. */
    public void requireRead(AppUser user, DatasetDef dataset) {
        if (!canRead(user.role(), dataset)) {
            log.warn("DENIED user={} role={} dataset={}", user.username(), user.role(), dataset.name());
            metrics.accessDenied(user.role().name(), "dataset");
            throw ApiException.forbidden("Your role (" + user.role() + ") does not have access to dataset '"
                    + dataset.name() + "'");
        }
    }

    /** Throws 403 unless the user may trigger a refresh. */
    public void requireRefresh(AppUser user) {
        if (!canRefresh(user.role())) {
            log.warn("DENIED user={} role={} action=refresh", user.username(), user.role());
            metrics.accessDenied(user.role().name(), "refresh");
            throw ApiException.forbidden("Your role (" + user.role() + ") may not refresh the data");
        }
    }
}
