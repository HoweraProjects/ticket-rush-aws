package demo.ticket.config;

import java.io.IOException;

import demo.ticket.common.AccessLogFilter;
import demo.ticket.common.ApiErrors;
import demo.ticket.common.ErrorCode;
import demo.ticket.user.CurrentUser;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.RequestCacheConfigurer;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfException;

/**
 * 規格書第 6 節：JSON 登入、session 存 DB、SPA 模式 CSRF（XSRF-TOKEN cookie ＋ X-XSRF-TOKEN 標頭）。
 */
@Configuration(proxyBeanMethods = false)
public class SecurityConfig {

    @Bean
    PasswordEncoder passwordEncoder(DemoProperties properties) {
        return new BCryptPasswordEncoder(properties.security().bcryptStrength());
    }

    @Bean
    SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    AuthenticationManager authenticationManager(UserDetailsService userDetailsService, PasswordEncoder passwordEncoder) {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(userDetailsService);
        provider.setPasswordEncoder(passwordEncoder);
        return new ProviderManager(provider);
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, SecurityContextRepository securityContextRepository,
            ApiErrors errors) throws Exception {
        http
                // webhook 由模擬金流呼叫，不帶 cookie，改以 HMAC 簽章驗證
                .csrf(csrf -> csrf.spa().ignoringRequestMatchers("/api/payment-webhooks"))
                .securityContext(context -> context.securityContextRepository(securityContextRepository))
                .addFilterAfter(SecurityConfig::recordUserForAccessLog, SecurityContextHolderFilter.class)
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/health", "/api/csrf", "/api/login").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/payment-webhooks").permitAll()
                        // 靜態頁面本身不含資料，資料都經過需要登入的 API；未登入時由頁面的 JS 轉到登入頁
                        .requestMatchers(HttpMethod.GET, "/", "/*.html", "/js/**", "/css/**", "/favicon.ico")
                        .permitAll()
                        .requestMatchers("/api/admin/**").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.POST, "/api/reservations").hasRole("BUYER")
                        .anyRequest().authenticated())
                .exceptionHandling(handling -> handling
                        .authenticationEntryPoint((request, response, ex) ->
                                errors.write(ErrorCode.UNAUTHENTICATED, request, response))
                        .accessDeniedHandler((request, response, ex) -> writeAccessDenied(errors, ex, request, response)))
                .logout(logout -> logout
                        .logoutUrl("/api/logout")
                        .logoutSuccessHandler((request, response, authentication) -> response.setStatus(204)))
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .requestCache(RequestCacheConfigurer::disable);
        return http.build();
    }

    /**
     * 存取日誌在 Security 鏈外面，那時 SecurityContext 已清掉；這裡在請求處理完後把使用者記到請求上。
     * 放在處理完之後，登入請求也記得到剛登入的使用者，被 403 擋下的請求也記得到是誰。
     */
    private static void recordUserForAccessLog(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        try {
            chain.doFilter(request, response);
        } finally {
            Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
            if (authentication != null && authentication.getPrincipal() instanceof CurrentUser user) {
                AccessLogFilter.recordUser((HttpServletRequest) request, user.id());
            }
        }
    }

    private static void writeAccessDenied(ApiErrors errors, Exception ex, HttpServletRequest request,
            HttpServletResponse response) throws IOException {
        errors.write(ex instanceof CsrfException ? ErrorCode.CSRF_INVALID : ErrorCode.FORBIDDEN, request, response);
    }
}
