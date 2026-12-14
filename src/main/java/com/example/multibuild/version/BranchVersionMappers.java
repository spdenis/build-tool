package com.example.multibuild.version;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

// Factory of BranchVersionMapper from configuration: '/' → '-' (always), then the case strategy
// snapshot.version.branch-case = keep (default) | lower | upper.
// Another strategy can be added to STRATEGIES, or provided as a BranchVersionMapper bean of its own.
@Configuration
public class BranchVersionMappers {

    static final Map<String, BranchVersionMapper> STRATEGIES = Map.of(
            "keep", BranchVersionMapper.KEEP_CASE,
            "lower", BranchVersionMapper.LOWER,
            "upper", BranchVersionMapper.UPPER);

    public static BranchVersionMapper of(String name) {
        String key = name == null || name.isBlank() ? "keep" : name.trim().toLowerCase(java.util.Locale.ROOT);
        BranchVersionMapper mapper = STRATEGIES.get(key);
        if (mapper == null) {
            throw new IllegalArgumentException("Unknown snapshot.version.branch-case '" + name + "': use one of "
                    + new java.util.TreeSet<>(STRATEGIES.keySet()));
        }
        return mapper;
    }

    @Bean
    public BranchVersionMapper branchVersionMapper(@Value("${snapshot.version.branch-case:keep}") String branchCase) {
        return of(branchCase);
    }
}
