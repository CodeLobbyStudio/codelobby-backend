
package pl.codelobby.auth.config;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import pl.codelobby.common.security.ApiRequestFilter;

/** Only for the web server: a one-off command (e.g. creating test accounts) runs without it. */
@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class SecurityConfig {

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            SecurityErrorHandler securityErrorHandler
    ) throws Exception {

        return http
                .csrf(AbstractHttpConfigurer::disable)

                .sessionManagement(session -> session
                        .sessionCreationPolicy(
                                SessionCreationPolicy.STATELESS
                        )
                )

                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)

                .addFilterAfter(new ApiRequestFilter(), BearerTokenAuthenticationFilter.class)

                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/auth/register",
                                "/api/auth/login",
                                "/api/auth/{provider}/session",
                                // The first sign-in screen (the address), and codes by e-mail.
                                "/api/auth/email/start",
                                "/api/auth/email/code",
                                "/api/auth/email/code/resend",
                                "/api/auth/email/code/verify",
                                // Links from e-mails: confirming the address, a new password.
                                "/api/auth/email/verify",
                                "/api/auth/password/forgot",
                                "/api/auth/password/reset",
                                // The session cookie: a new access token, signing out on this device.
                                "/api/auth/refresh",
                                "/api/auth/logout"
                        ).permitAll()

                        .requestMatchers(
                                HttpMethod.GET,
                                "/actuator/health",
                                // How much grading the server does now: hosts read it before signing in too.
                                "/api/capacity",
                                // Signing in with a provider: off to it and back, before there is a session.
                                "/api/auth/{provider}/start",
                                "/api/auth/{provider}/callback"
                        ).permitAll()

                        .anyRequest().authenticated()
                )

                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint(
                                securityErrorHandler
                        )
                        .accessDeniedHandler(
                                securityErrorHandler
                        )
                )

                .oauth2ResourceServer(oauth -> oauth
                        .authenticationEntryPoint(
                                securityErrorHandler
                        )
                        .accessDeniedHandler(
                                securityErrorHandler
                        )
                        .jwt(Customizer.withDefaults())
                )

                .build();
    }
}
