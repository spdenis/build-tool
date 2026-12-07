package com.example.multibuild.model;

import com.fasterxml.jackson.annotation.JsonCreator;

// Which part of the latest release a release of an externally versioned Gradle repo raises (see ReleaseVersions).
public enum ReleaseBump {
    MINOR, MAJOR;

    @JsonCreator
    public static ReleaseBump fromValue(String value) {
        if (value == null || value.isBlank()) return null;
        return switch (value.trim().toUpperCase()) {
            case "MINOR" -> MINOR;
            case "MAJOR" -> MAJOR;
            default -> throw new IllegalArgumentException("Unknown release bump: '" + value
                    + "'. Valid values: minor, major");
        };
    }
}
