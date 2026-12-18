package de.cooperr.chaos.controller.config;

import jakarta.servlet.http.HttpServletRequest;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.CsrfConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.preauth.AbstractPreAuthenticatedProcessingFilter;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationProvider;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;
import org.springframework.security.web.authentication.preauth.RequestHeaderAuthenticationFilter;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Login comes from Authelia: Traefik asks Authelia for every request and passes the user and their groups on as
 * headers. The controller trusts these headers, so it must only be reachable through Traefik.
 */
@Configuration
@EnableConfigurationProperties(AuthProperties.class)
public class SecurityConfig {

    static final String USER_HEADER = "Remote-User";
    static final String GROUPS_HEADER = "Remote-Groups";

    public static final String ADMIN_ROLE = "ADMIN";
    static final String VIEWER_ROLE = "VIEWER";

    private final List<String> adminGroups;

    public SecurityConfig(AuthProperties authProperties) {
        this.adminGroups = List.copyOf(authProperties.adminGroups());
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) {
        PreAuthenticatedAuthenticationProvider authenticationProvider = new PreAuthenticatedAuthenticationProvider();
        authenticationProvider.setPreAuthenticatedUserDetailsService(this::toUser);

        RequestHeaderAuthenticationFilter headerFilter = createHeaderFilter(authenticationProvider);

        return http
                .addFilterAt(headerFilter, AbstractPreAuthenticatedProcessingFilter.class)
                .sessionManagement(session -> session
                        .sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // token in the cookie XSRF-TOKEN, app.js sends it back in the header X-XSRF-TOKEN
                .csrf(CsrfConfigurer::spa)
                // without this, a missing login is answered with 403 instead of 401
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .authorizeHttpRequests(auth -> auth
                        // Prometheus and the CI smoke test call these directly, Traefik does not route /actuator
                        .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/prometheus").permitAll()
                        .requestMatchers(HttpMethod.POST, "/services/**", "/load").hasRole(ADMIN_ROLE)
                        .requestMatchers(HttpMethod.GET, "/**").hasAnyRole(VIEWER_ROLE, ADMIN_ROLE)
                        .anyRequest().denyAll())
                .build();
    }

    private static @NonNull RequestHeaderAuthenticationFilter createHeaderFilter(
            PreAuthenticatedAuthenticationProvider authenticationProvider) {
        RequestHeaderAuthenticationFilter headerFilter = new RequestHeaderAuthenticationFilter() {

            // an empty user header counts as missing, the request stays anonymous
            @Override
            protected @Nullable Object getPreAuthenticatedPrincipal(HttpServletRequest request) {
                String user = request.getHeader(USER_HEADER);
                return user == null || user.isBlank() ? null : user;
            }

            // the groups travel as "credentials" to toUser; never null, the provider rejects a login without credentials
            @Override
            protected Object getPreAuthenticatedCredentials(HttpServletRequest request) {
                return Objects.requireNonNullElse(request.getHeader(GROUPS_HEADER), "");
            }
        };
        // the default stores the login in an HTTP session, every request brings its headers anyway
        headerFilter.setSecurityContextRepository(new RequestAttributeSecurityContextRepository());
        headerFilter.setAuthenticationManager(new ProviderManager(authenticationProvider));
        return headerFilter;
    }

    private UserDetails toUser(PreAuthenticatedAuthenticationToken token) {
        // every logged-in user may look, Authelia decides who may log in at all
        String groupsHeader = (String) Objects.requireNonNull(token.getCredentials());
        boolean admin = Arrays.stream(groupsHeader.split(","))
                .map(String::trim)
                .anyMatch(adminGroups::contains);
        String[] roles = admin ? new String[]{VIEWER_ROLE, ADMIN_ROLE} : new String[]{VIEWER_ROLE};

        return User.withUsername(token.getName())
                .password("")
                .roles(roles)
                .build();
    }
}
