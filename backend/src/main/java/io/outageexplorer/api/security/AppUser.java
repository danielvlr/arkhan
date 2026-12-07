package io.outageexplorer.api.security;

import org.springframework.security.oauth2.jwt.Jwt;

/** The authenticated caller, as far as authorization is concerned: who, and in which role. */
public record AppUser(String username, Role role) {

    /** Built from a token this service signed and Spring Security has already verified. */
    public static AppUser from(Jwt jwt) {
        return new AppUser(jwt.getSubject(), Role.valueOf(jwt.getClaimAsString(TokenService.ROLE_CLAIM)));
    }
}
