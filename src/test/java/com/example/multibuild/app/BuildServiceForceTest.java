package com.example.multibuild.app;

import com.example.multibuild.model.BuildServiceType;
import com.example.multibuild.model.RepoConfig;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class BuildServiceForceTest {

    private static RepoConfig repo(BuildServiceType type) {
        RepoConfig c = new RepoConfig();
        c.setBuildService(type);
        return c;
    }

    @Test
    void force_overridesEveryPerRepoBuildService() {
        List<RepoConfig> repos = List.of(repo(BuildServiceType.LIGHTSPEED), repo(null), repo(BuildServiceType.TEAMCITY));
        Main.forceBuildService(repos, "local");
        assertThat(repos).extracting(RepoConfig::getBuildService).containsOnly(BuildServiceType.LOCAL);
    }

    @Test
    void blank_keepsPerRepoBuildService() {
        List<RepoConfig> repos = List.of(repo(BuildServiceType.LIGHTSPEED), repo(null));
        Main.forceBuildService(repos, "");
        assertThat(repos).extracting(RepoConfig::getBuildService).containsExactly(BuildServiceType.LIGHTSPEED, null);
    }

    // The services' default: build.service.force when set, else build.service, else local; blank counts as unset.
    static class Holder {
        BuildServiceType value;

        @org.springframework.beans.factory.annotation.Autowired
        void set(@org.springframework.beans.factory.annotation.Value("${build.service.force:}") String force,
                 @org.springframework.beans.factory.annotation.Value("${build.service:}") String service) {
            value = BuildServiceType.defaultOf(force, service);
        }
    }

    private static BuildServiceType resolve(Map<String, Object> props) {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("t", props));
            ctx.register(Holder.class);
            ctx.refresh();
            return ctx.getBean(Holder.class).value;
        }
    }

    @Test
    void defaultService_prefersForce_andBlankFallsThrough() {
        assertThat(resolve(Map.of("build.service", "lightspeed", "build.service.force", "local"))).isEqualTo(BuildServiceType.LOCAL);
        assertThat(resolve(Map.of("build.service", "lightspeed"))).isEqualTo(BuildServiceType.LIGHTSPEED);
        assertThat(resolve(Map.of())).isEqualTo(BuildServiceType.LOCAL);
        // `build.service.force=` used to resolve to null
        assertThat(resolve(Map.of("build.service", "local", "build.service.force", ""))).isEqualTo(BuildServiceType.LOCAL);
        assertThat(resolve(Map.of("build.service", "lightspeed", "build.service.force", " "))).isEqualTo(BuildServiceType.LIGHTSPEED);
        assertThat(resolve(Map.of("build.service", ""))).isEqualTo(BuildServiceType.LOCAL);
    }
}
