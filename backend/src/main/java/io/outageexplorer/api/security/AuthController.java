package io.outageexplorer.api.security;

import io.outageexplorer.api.error.ApiException;
import io.outageexplorer.api.monitoring.AppMetrics;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    public record LoginRequest(@NotBlank String username, @NotBlank String password) {}

    public record UserView(String username, Role role, boolean canRefresh) {}

    public record LoginResponse(String token, String tokenType, Instant expiresAt, UserView user) {}

    private final UserStore users;
    private final TokenService tokens;
    private final AccessPolicy policy;
    private final AppMetrics metrics;

    public AuthController(UserStore users, TokenService tokens, AccessPolicy policy, AppMetrics metrics) {
        this.metrics = metrics;
        this.users = users;
        this.tokens = tokens;
        this.policy = policy;
    }

    @PostMapping("/auth/login")
    public LoginResponse login(@Valid @RequestBody LoginRequest request) {
        AppUser user = users.authenticate(request.username(), request.password()).orElseThrow(() -> {
            log.warn("Failed login for username '{}'", request.username());
            metrics.login("failure");
            // Same answer for an unknown user and a wrong password.
            return new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Wrong username or password");
        });
        metrics.login("success");
        TokenService.IssuedToken token = tokens.issue(user);
        return new LoginResponse(token.value(), "Bearer", token.expiresAt(), view(user));
    }

    @GetMapping("/me")
    public UserView me(@AuthenticationPrincipal Jwt jwt) {
        return view(AppUser.from(jwt));
    }

    private UserView view(AppUser user) {
        return new UserView(user.username(), user.role(), policy.canRefresh(user.role()));
    }
}
