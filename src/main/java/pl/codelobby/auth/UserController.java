package pl.codelobby.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestHeader;
import pl.codelobby.auth.dto.ChangeEmailRequest;
import pl.codelobby.auth.dto.DeleteAccountRequest;
import pl.codelobby.auth.dto.RegisterResponse;

import java.time.Duration;
import java.time.LocalDate;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import pl.codelobby.auth.dto.UserProfileResponse;
import pl.codelobby.auth.dto.UpdateProfileRequest;
import pl.codelobby.common.error.ApiException;

@RestController
@RequestMapping("/api/users")
public class UserController {

    private final UserService userService;
    private final AccountSettings settings;

    public UserController(UserService userService, AccountSettings settings) {
        this.userService = userService;
        this.settings = settings;
    }

    /** A new address: a link goes to it; the account changes when the link is opened. */
    @PostMapping("/me/email")
    public ResponseEntity<RegisterResponse> changeEmail(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody ChangeEmailRequest request,
            @RequestHeader(name = HttpHeaders.ORIGIN, required = false) String origin
    ) {
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(settings.changeEmail(userId(jwt), request.email(), request.password(), origin));
    }

    /** A copy of everything the account holds, as a JSON file. */
    @GetMapping("/me/export")
    public ResponseEntity<Map<String, Object>> export(@AuthenticationPrincipal Jwt jwt) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"codelobby-dane-" + LocalDate.now() + ".json\"")
                .body(settings.export(userId(jwt)));
    }

    /** Deleting the account for good; the session cookie goes with it. */
    @PostMapping("/me/delete")
    public ResponseEntity<Void> deleteAccount(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody DeleteAccountRequest request,
            HttpServletRequest http
    ) {
        settings.deleteAccount(userId(jwt), request.confirmEmail(), request.password());
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, AuthController.sessionCookie(http, "", Duration.ZERO).toString())
                .build();
    }

    @GetMapping("/me")
    public UserProfileResponse me(
            @AuthenticationPrincipal Jwt jwt
    ) {
        return userService.getProfile(userId(jwt));
    }

    @PostMapping("/me")
    public UserProfileResponse updateProfile(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody UpdateProfileRequest request
    ) {
        return userService.updateProfile(userId(jwt), request);
    }

    private Long userId(Jwt jwt) {
        if (jwt == null) {
            throw invalidToken();
        }

        try {
            return Long.valueOf(jwt.getSubject());
        } catch (NumberFormatException exception) {
            throw invalidToken();
        }

    }

    private ApiException invalidToken() {
        return new ApiException(
                HttpStatus.UNAUTHORIZED,
                "INVALID_TOKEN",
                "Invalid access token"
        );
    }
}
