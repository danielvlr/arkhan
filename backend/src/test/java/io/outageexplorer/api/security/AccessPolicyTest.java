package io.outageexplorer.api.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.outageexplorer.api.catalog.DatasetDef;
import io.outageexplorer.api.catalog.Sensitivity;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.outageexplorer.api.error.ApiException;
import io.outageexplorer.api.monitoring.AppMetrics;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The whole permission matrix in one place. If a rule changes, this is the test that should change with it. */
class AccessPolicyTest {

    private final AccessPolicy policy = new AccessPolicy(new AppMetrics(new SimpleMeterRegistry()));

    private static DatasetDef dataset(Sensitivity sensitivity) {
        return new DatasetDef("d", "D", "", sensitivity, "", List.of(), null, null, Map.of(), null);
    }

    @ParameterizedTest
    @CsvSource({
        "VIEWER,  NATIONAL, true",
        "VIEWER,  DETAIL,   false",
        "ANALYST, NATIONAL, true",
        "ANALYST, DETAIL,   true",
        "ADMIN,   NATIONAL, true",
        "ADMIN,   DETAIL,   true",
    })
    void whoMayReadWhat(Role role, Sensitivity sensitivity, boolean allowed) {
        assertThat(policy.canRead(role, dataset(sensitivity))).isEqualTo(allowed);
    }

    @ParameterizedTest
    @CsvSource({"VIEWER, false", "ANALYST, false", "ADMIN, true"})
    void whoMayRefresh(Role role, boolean allowed) {
        assertThat(policy.canRefresh(role)).isEqualTo(allowed);
    }

    @Test
    void requireMethodsThrowForbiddenWithTheReason() {
        AppUser viewer = new AppUser("v", Role.VIEWER);

        assertThatThrownBy(() -> policy.requireRead(viewer, dataset(Sensitivity.DETAIL)))
                .isInstanceOf(ApiException.class).hasMessageContaining("VIEWER").hasMessageContaining("'d'");
        assertThatThrownBy(() -> policy.requireRefresh(viewer)).isInstanceOf(ApiException.class)
                .hasMessageContaining("may not refresh");
        policy.requireRead(viewer, dataset(Sensitivity.NATIONAL));
        policy.requireRefresh(new AppUser("a", Role.ADMIN));
    }
}
