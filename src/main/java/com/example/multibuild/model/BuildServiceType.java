package com.example.multibuild.model;

import com.fasterxml.jackson.annotation.JsonCreator;

public enum BuildServiceType {
    LOCAL, TEAMCITY, LIGHTSPEED, DUMMY;

    // The global default build service: the first non-blank of build.service.force and build.service, else LOCAL.
    public static BuildServiceType defaultOf(String force, String service) {
        if (force != null && !force.isBlank()) return fromValue(force.trim());
        if (service != null && !service.isBlank()) return fromValue(service.trim());
        return LOCAL;
    }

    @JsonCreator
    public static BuildServiceType fromValue(String value) {
        if (value == null) return null;
        return switch (value.toUpperCase()) {
            case "LOCAL" -> LOCAL;
            case "TEAMCITY" -> TEAMCITY;
            case "LIGHTSPEED" -> LIGHTSPEED;
            case "DUMMY" -> DUMMY;
            default -> throw new IllegalArgumentException("Unknown build service type: '" + value +
                    "'. Valid values: local, teamcity, lightspeed, dummy");
        };
    }
}
