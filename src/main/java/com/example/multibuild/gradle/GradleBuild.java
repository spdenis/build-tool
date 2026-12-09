package com.example.multibuild.gradle;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Project structure of a Gradle build: the root project plus every project included in
// settings.gradle(.kts), with their directories and build scripts.
final class GradleBuild {

    record Project(String path, String name, Path dir, Path buildFile) {
        boolean isRoot() { return ":".equals(path); }
    }

    private static final Pattern ROOT_NAME =
            Pattern.compile("rootProject\\.name\\s*=\\s*[\"']([^\"']+)[\"']");
    private static final Pattern INCLUDE =
            Pattern.compile("\\binclude\\s*\\(?((?:\\s*[\"'][^\"'\\n]+[\"']\\s*,?)+)\\)?");
    // include(*arrayOf("a", "b")) / include(*listOf(...).toTypedArray())
    private static final Pattern INCLUDE_SPREAD = Pattern.compile(
            "\\binclude\\s*\\(\\s*\\*\\s*(?:arrayOf|listOf|setOf)\\s*\\(((?:\\s*[\"'][^\"'\\n]+[\"']\\s*,?)+)\\)");
    // listOf("a", "b").forEach { include(it) } / ["a", "b"].each { include it }
    private static final Pattern INCLUDE_EACH = Pattern.compile(
            "(?:(?:arrayOf|listOf|setOf|mutableListOf)\\s*\\(|\\[)((?:\\s*[\"'][^\"'\\n]+[\"']\\s*,?)+)[)\\]]"
                    + "\\s*\\.\\s*(?:forEach|each)\\s*\\{[^{}]*?\\binclude\\b");
    private static final Pattern ANY_INCLUDE = Pattern.compile("\\binclude\\s*[(\"' ]");
    private static final java.util.Set<String> WARNED = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(GradleBuild.class);
    private static final Pattern QUOTED = Pattern.compile("[\"']([^\"'\\n]+)[\"']");
    private static final Pattern PROJECT_DIR = Pattern.compile(
            "project\\(\\s*[\"']([^\"']+)[\"']\\s*\\)\\.projectDir\\s*=\\s*(?:file|File)\\(\\s*[\"']([^\"']+)[\"']\\s*\\)");

    final Path root;
    final String rootName;
    final List<Project> projects;   // root first, then subprojects in declaration order
    final Map<String, String> rootProperties;

    private GradleBuild(Path root, String rootName, List<Project> projects, Map<String, String> rootProperties) {
        this.root = root;
        this.rootName = rootName;
        this.projects = projects;
        this.rootProperties = rootProperties;
    }

    static GradleBuild load(Path repoRoot) {
        GradleScript settings = GradleScript.read(firstExisting(repoRoot, "settings.gradle", "settings.gradle.kts"));
        if (settings != null && Files.isRegularFile(repoRoot.resolve("settings.gradle"))
                && Files.isRegularFile(repoRoot.resolve("settings.gradle.kts"))
                && WARNED.add(repoRoot + ":both")) {
            log.warn("[{}] has both settings.gradle and settings.gradle.kts: settings.gradle is read (as Gradle does)"
                    + " — remove the stale one", repoRoot.getFileName());
        }
        String rootName = repoRoot.getFileName().toString();
        Map<String, Path> dirByPath = new LinkedHashMap<>();

        if (settings != null) {
            Matcher nm = ROOT_NAME.matcher(settings.text);
            while (nm.find()) {
                if (settings.isCode(nm.start())) { rootName = nm.group(1); break; }
            }
            java.util.Set<Integer> understood = new java.util.HashSet<>();
            List<String> includeArgs = new ArrayList<>();
            for (Pattern pattern : List.of(INCLUDE, INCLUDE_SPREAD, INCLUDE_EACH)) {
                Matcher im = pattern.matcher(settings.text);
                while (im.find()) {
                    // a string template ("$x", "${x}") is a computed path: reported below as not understood
                    if (!settings.isCode(im.start()) || im.group(1).contains("$")) continue;
                    includeArgs.add(im.group(1));
                    int inc = settings.text.indexOf("include", im.start());
                    if (pattern == INCLUDE_EACH) inc = im.end() - "include".length();
                    understood.add(inc);
                }
            }
            // an include the tool cannot read (computed paths): its projects are missing from the build order
            Matcher any = ANY_INCLUDE.matcher(settings.text);
            while (any.find()) {
                if (!settings.isCode(any.start()) || understood.contains(any.start())) continue;
                if (WARNED.add(repoRoot + ":" + any.start())) {
                    int ls = settings.text.lastIndexOf('\n', any.start()) + 1;
                    int le = settings.text.indexOf('\n', any.start());
                    log.warn("[{}] include not understood in {} (only literal project paths are read), its projects"
                                    + " are ignored: {}", repoRoot.getFileName(), settings.file.getFileName(),
                            settings.text.substring(ls, le < 0 ? settings.text.length() : le).trim());
                }
            }
            for (String args : includeArgs) {
                Matcher q = QUOTED.matcher(args);
                while (q.find()) {
                    String path = normalize(q.group(1));
                    // include ':a:b' implicitly includes ':a' as well.
                    String[] segments = path.substring(1).split(":");
                    StringBuilder prefix = new StringBuilder();
                    for (String seg : segments) {
                        prefix.append(':').append(seg);
                        String p = prefix.toString();
                        dirByPath.putIfAbsent(p, repoRoot.resolve(p.substring(1).replace(':', '/')));
                    }
                }
            }
            Matcher dm = PROJECT_DIR.matcher(settings.text);
            while (dm.find()) {
                if (!settings.isCode(dm.start())) continue;
                String path = normalize(dm.group(1));
                if (dirByPath.containsKey(path)) {
                    dirByPath.put(path, repoRoot.resolve(dm.group(2)).normalize());
                }
            }
        }

        List<Project> projects = new ArrayList<>();
        projects.add(new Project(":", rootName, repoRoot, buildFileIn(repoRoot)));
        dirByPath.forEach((path, dir) -> projects.add(
                new Project(path, path.substring(path.lastIndexOf(':') + 1), dir, buildFileIn(dir))));

        return new GradleBuild(repoRoot, rootName, projects,
                GradleProperties.read(repoRoot.resolve(GradleProperties.FILE_NAME)));
    }

    boolean isMultiProject() {
        return projects.size() > 1;
    }

    Project rootProject() {
        return projects.get(0);
    }

    static Path buildFileIn(Path dir) {
        return firstExisting(dir, "build.gradle", "build.gradle.kts");
    }

    private static Path firstExisting(Path dir, String... names) {
        for (String n : names) {
            Path p = dir.resolve(n);
            if (Files.isRegularFile(p)) return p;
        }
        return null;
    }

    private static String normalize(String includePath) {
        String p = includePath.trim();
        return p.startsWith(":") ? p : ":" + p;
    }
}
