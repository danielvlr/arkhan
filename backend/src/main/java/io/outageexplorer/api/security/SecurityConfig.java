package io.outageexplorer.api.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.outageexplorer.api.error.ApiError;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Authentication only: who may reach the API at all. Every request except login and the health
 * probe must carry a valid token. What an authenticated user may then do is decided by
 * {@link AccessPolicy}, called from the services, so that the rule sits next to the data access
 * it protects instead of in URL patterns.
 */
@Configuration
public class SecurityConfig {

    @Bean
    SecurityFilterChain filterChain(HttpSecurity http, ObjectMapper json) throws Exception {
        http
                // No cookies and no server-side session: the token in the Authorization header is
                // the only credential, so there is nothing for a cross-site request to ride on.
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/auth/login", "/actuator/health").permitAll()
                        .anyRequest().authenticated())
                .oauth2ResourceServer(oauth -> oauth
                        .jwt(jwt -> { })
                        .authenticationEntryPoint((request, response, e) -> write(response, json, 401,
                                "UNAUTHENTICATED", "Sign in and send the token as 'Authorization: Bearer <token>'")))
                .exceptionHandling(handling -> handling
                        .authenticationEntryPoint((request, response, e) -> write(response, json, 401,
                                "UNAUTHENTICATED", "Sign in and send the token as 'Authorization: Bearer <token>'"))
                        .accessDeniedHandler((request, response, e) -> write(response, json, 403, "FORBIDDEN",
                                "You do not have access to this resource")));
        return http.build();
    }

    @Bean
    JwtDecoder jwtDecoder(TokenService tokens) {
        return tokens.decoder();
    }

    private static void write(HttpServletResponse response, ObjectMapper json, int status, String code,
            String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        json.writeValue(response.getOutputStream(), ApiError.of(code, message));
    }
}
