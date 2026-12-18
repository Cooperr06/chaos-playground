package de.cooperr.chaos.controller.config;

import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * Adds the headers Traefik sets after Authelia has checked the login, for tests with MockMvc.
 * Public because the controller tests live in another package.
 */
public final class AutheliaHeaders {

    private AutheliaHeaders() {
    }

    public static RequestPostProcessor admin() {
        return user("prof", "profs");
    }

    public static RequestPostProcessor viewer() {
        return user("guest", "viewers");
    }

    // as Traefik sends it for a user without groups: Authelia then sets no Remote-Groups
    public static RequestPostProcessor userWithoutGroups(String name) {
        return request -> {
            request.addHeader(SecurityConfig.USER_HEADER, name);
            return request;
        };
    }

    public static RequestPostProcessor user(String name, String groups) {
        return request -> {
            request.addHeader(SecurityConfig.USER_HEADER, name);
            request.addHeader(SecurityConfig.GROUPS_HEADER, groups);
            return request;
        };
    }
}
