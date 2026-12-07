package io.outageexplorer.api.refresh;

import io.outageexplorer.api.error.ApiException;
import io.outageexplorer.api.refresh.RefreshService.Job;
import io.outageexplorer.api.security.AppUser;
import io.outageexplorer.connector.Connector;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/refresh")
public class RefreshController {

    /** {@code mode}: "incremental" (default) or "full". */
    public record RefreshRequest(String mode) {}

    private final RefreshService refresh;

    public RefreshController(RefreshService refresh) {
        this.refresh = refresh;
    }

    /** Starts a refresh and returns 202 with the job; poll {@code GET /api/refresh/{id}} for the outcome. */
    @PostMapping
    public ResponseEntity<Job> start(@AuthenticationPrincipal Jwt jwt,
            @RequestBody(required = false) RefreshRequest request) {
        Connector.Mode mode = Connector.Mode.INCREMENTAL;
        if (request != null && request.mode() != null) {
            try {
                mode = Connector.Mode.valueOf(request.mode().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest("INVALID_REQUEST", "mode must be 'incremental' or 'full'");
            }
        }
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(refresh.start(AppUser.from(jwt), mode));
    }

    @GetMapping("/{id}")
    public Job get(@AuthenticationPrincipal Jwt jwt, @PathVariable String id) {
        return refresh.get(AppUser.from(jwt), id);
    }

    @GetMapping
    public List<Job> recent(@AuthenticationPrincipal Jwt jwt) {
        return refresh.recent(AppUser.from(jwt));
    }
}
