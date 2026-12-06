package pl.codelobby.common.security;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.filter.ShallowEtagHeaderFilter;

/**
 * Lobby reads get a shallow ETag, so a browser that revalidates ("Cache-Control: no-cache,
 * private", set by {@link ApiRequestFilter}) receives 304 without a body when nothing changed.
 * The event stream is excluded: it never ends and must not be buffered.
 */
@Configuration(proxyBeanMethods = false)
@org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication(
        type = org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication.Type.SERVLET)
class LobbyCachingConfiguration {
    @Bean
    FilterRegistrationBean<ShallowEtagHeaderFilter> lobbyEtagFilter() {
        var filter = new ShallowEtagHeaderFilter() {
            @Override
            protected boolean shouldNotFilter(HttpServletRequest request) {
                String path = request.getRequestURI().substring(request.getContextPath().length());
                return !"GET".equals(request.getMethod()) || path.endsWith("/events");
            }
        };
        // Runs inside Spring Security, after the request filter has set Cache-Control.
        var registration = new FilterRegistrationBean<ShallowEtagHeaderFilter>(filter);
        registration.addUrlPatterns("/api/lobbies", "/api/lobbies/*");
        registration.setName("lobbyEtagFilter");
        return registration;
    }
}
