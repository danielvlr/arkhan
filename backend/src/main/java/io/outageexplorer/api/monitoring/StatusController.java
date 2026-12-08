package io.outageexplorer.api.monitoring;

import io.outageexplorer.api.monitoring.DataHealth.Snapshot;
import io.outageexplorer.api.refresh.RefreshService;
import io.outageexplorer.api.security.AccessPolicy;
import io.outageexplorer.api.security.AppUser;
import io.outageexplorer.api.security.Role;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The in-app side of monitoring: what a signed-in user should know before trusting the screen.
 * Everyone learns how recent the data is. What went wrong with a refresh, and the data-quality
 * findings, are for the roles that can act on them or that may see detail data.
 */
@RestController
@RequestMapping("/api/status")
public class StatusController {

    public record Alert(String level, String code, String message) {}

    public record Status(LocalDate dataThrough, Long dataAgeDays, Instant loadedAt, List<Alert> alerts) {}

    private final DataHealth health;
    private final RefreshService refresh;
    private final AccessPolicy policy;

    public StatusController(DataHealth health, RefreshService refresh, AccessPolicy policy) {
        this.health = health;
        this.refresh = refresh;
        this.policy = policy;
    }

    @GetMapping
    public Status status(@AuthenticationPrincipal Jwt jwt) {
        AppUser user = AppUser.from(jwt);
        Snapshot snapshot = health.snapshot();
        List<Alert> alerts = new ArrayList<>();
        if (snapshot.latestPeriod() == null) {
            alerts.add(new Alert("error", "NO_DATA", "No data has been loaded yet. An Admin needs to run a refresh."));
        } else if (health.stale()) {
            alerts.add(new Alert("warning", "DATA_STALE", "The data ends on " + snapshot.latestPeriod() + ", "
                    + health.ageInDays() + " days ago. It is considered stale after " + health.staleAfterDays()
                    + " days."));
        }
        if (policy.canRefresh(user.role())) {
            refresh.latest().filter(job -> job.status() == RefreshService.JobStatus.FAILED
                    || job.status() == RefreshService.JobStatus.PARTIAL).ifPresent(job -> alerts.add(new Alert(
                            "error", "REFRESH_FAILED", "The last refresh " + (job.status()
                                    == RefreshService.JobStatus.PARTIAL ? "only partly succeeded" : "failed") + ": "
                                    + job.message())));
        }
        // The findings name facilities and generators, so only roles cleared for detail hear of them.
        if (user.role() != Role.VIEWER && snapshot.errorFindings() > 0) {
            alerts.add(new Alert("error", "DATA_QUALITY", snapshot.errorFindings()
                    + " data-quality errors in the current data. See the dq_issues dataset."));
        }
        return new Status(snapshot.latestPeriod(), health.ageInDays(), snapshot.loadedAt(), alerts);
    }
}
