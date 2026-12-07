package com.example.multibuild.model;

import com.fasterxml.jackson.annotation.JsonCreator;

// Where a Gradle repo's version comes from (repos.json "versionSource", overriding gradle.version.external).
public enum VersionSource {
    // -P<gradle.version.property>=<version> on the build's command line; nothing in the repo
    PROPERTY,
    // the version declared in the repo's files (gradle.properties / build script)
    FILE;

    @JsonCreator
    public static VersionSource fromValue(String value) {
        if (value == null || value.isBlank()) return null;
        return switch (value.trim().toUpperCase()) {
            case "PROPERTY" -> PROPERTY;
            case "FILE" -> FILE;
            default -> throw new IllegalArgumentException("Unknown versionSource: '" + value
                    + "'. Valid values: property, file");
        };
    }
}
