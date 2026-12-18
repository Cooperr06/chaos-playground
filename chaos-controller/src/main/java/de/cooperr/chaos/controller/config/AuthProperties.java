package de.cooperr.chaos.controller.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/**
 * Which Authelia groups may change chaos, containers and load. Every other logged-in user may only look.
 *
 * @param adminGroups groups whose members get the role admin, e.g. {@code admins} and {@code profs}
 */
@ConfigurationProperties("chaos-controller.auth")
public record AuthProperties(List<String> adminGroups) {
}
