package demo.ticket.user;

import java.time.Duration;
import java.util.Map;

import demo.ticket.common.ApiErrors;
import demo.ticket.common.ApiException;
import demo.ticket.common.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 規格書第 6.1 節的 /api/csrf、/api/login、/api/me；登出由 Spring Security 處理 /api/logout。 */
@RestController
@RequestMapping("/api")
public class AuthController {

    private final AuthenticationManager authenticationManager;
    private final SecurityContextRepository securityContextRepository;
    private final LoginAttemptLimiter limiter;
    private final ApiErrors errors;
    private final SecurityContextHolderStrategy contextHolder = SecurityContextHolder.getContextHolderStrategy();

    public AuthController(AuthenticationManager authenticationManager,
            SecurityContextRepository securityContextRepository, LoginAttemptLimiter limiter, ApiErrors errors) {
        this.authenticationManager = authenticationManager;
        this.securityContextRepository = securityContextRepository;
        this.limiter = limiter;
        this.errors = errors;
    }

    /** 讓前端與 k6 在第一次寫入前取得 CSRF token；同時會寫出 XSRF-TOKEN cookie。 */
    @GetMapping("/csrf")
    Map<String, String> csrf(CsrfToken token) {
        return Map.of("headerName", token.getHeaderName(), "token", token.getToken());
    }

    @PostMapping("/login")
    ResponseEntity<?> login(@Valid @RequestBody LoginRequest body, HttpServletRequest request,
            HttpServletResponse response) {
        String username = body.username().trim();
        Duration locked = limiter.lockRemaining(username);
        if (!locked.isZero()) {
            long retryAfter = Math.max(1, (locked.toMillis() + 999) / 1000);
            return ResponseEntity.status(ErrorCode.LOGIN_LOCKED.status())
                    .header(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter))
                    .body(errors.of(ErrorCode.LOGIN_LOCKED, request));
        }

        Authentication authentication;
        try {
            authentication = authenticationManager.authenticate(
                    UsernamePasswordAuthenticationToken.unauthenticated(username, body.password()));
        } catch (AuthenticationException ex) {
            limiter.recordFailure(username);
            throw new ApiException(ErrorCode.INVALID_CREDENTIALS);
        }
        limiter.recordSuccess(username);

        // 防 session fixation：登入前若已有 session，換掉它的 ID
        if (request.getSession(false) != null) {
            request.changeSessionId();
        }
        SecurityContext context = contextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        contextHolder.setContext(context);
        securityContextRepository.saveContext(context, request, response);

        return ResponseEntity.ok(MeResponse.of((CurrentUser) authentication.getPrincipal()));
    }

    @GetMapping("/me")
    MeResponse me(@AuthenticationPrincipal CurrentUser user) {
        return MeResponse.of(user);
    }

    record LoginRequest(@NotBlank @Size(max = 64) String username, @NotBlank @Size(max = 128) String password) {
    }

    record MeResponse(long userId, String username, String role) {
        static MeResponse of(CurrentUser user) {
            return new MeResponse(user.id(), user.getUsername(), user.role().name());
        }
    }
}
