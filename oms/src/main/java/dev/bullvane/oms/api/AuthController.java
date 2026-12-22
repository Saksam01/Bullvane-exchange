package dev.bullvane.oms.api;

import dev.bullvane.oms.api.Dtos.AuthResponse;
import dev.bullvane.oms.api.Dtos.UserView;
import dev.bullvane.oms.auth.CurrentUser;
import dev.bullvane.oms.auth.TokenService;
import dev.bullvane.oms.auth.UserService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AuthController {

    private final UserService users;
    private final TokenService tokens;

    AuthController(UserService users, TokenService tokens) {
        this.users = users;
        this.tokens = tokens;
    }

    @PostMapping("/v1/auth/signup")
    @ResponseStatus(HttpStatus.CREATED)
    AuthResponse signup(@Valid @RequestBody Dtos.SignupRequest req) {
        return respond(users.signup(req.email(), req.password(), req.displayName(), "TRADER"));
    }

    @PostMapping("/v1/auth/login")
    AuthResponse login(@Valid @RequestBody Dtos.LoginRequest req) {
        return respond(users.login(req.email(), req.password()));
    }

    @PostMapping("/v1/auth/refresh")
    AuthResponse refresh(@Valid @RequestBody Dtos.RefreshRequest req) {
        return respond(users.get(tokens.consume(req.refreshToken())));
    }

    @PostMapping("/v1/auth/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void logout(@Valid @RequestBody Dtos.RefreshRequest req) {
        tokens.revoke(req.refreshToken());
    }

    @GetMapping("/v1/me")
    UserView me(@AuthenticationPrincipal Jwt jwt) {
        UserService.User u = users.get(CurrentUser.id(jwt));
        return new UserView(u.id(), u.email(), u.displayName(), u.role());
    }

    private AuthResponse respond(UserService.User u) {
        TokenService.Tokens t = tokens.issue(u.id(), u.email(), u.role());
        return new AuthResponse(t.accessToken(), t.refreshToken(), t.expiresInSeconds(),
                new UserView(u.id(), u.email(), u.displayName(), u.role()));
    }
}
