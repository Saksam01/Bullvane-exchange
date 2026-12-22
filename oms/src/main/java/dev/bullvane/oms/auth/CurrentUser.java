package dev.bullvane.oms.auth;

import org.springframework.security.oauth2.jwt.Jwt;

/** The authenticated user, taken from the access token's subject. */
public final class CurrentUser {

    private CurrentUser() {
    }

    public static long id(Jwt jwt) {
        return Long.parseLong(jwt.getSubject());
    }
}
