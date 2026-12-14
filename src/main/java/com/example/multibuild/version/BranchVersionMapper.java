package com.example.multibuild.version;

import java.util.Locale;

// Strategy turning the integration branch name into the text it contributes to a version
// (<branch>-SNAPSHOT, <base>-<branch>-SNAPSHOT, the -P version of externally versioned Gradle repos).
// The git branch itself is never renamed: only the version text is mapped.
@FunctionalInterface
public interface BranchVersionMapper {

    String map(String branch);

    // '/' → '-': a version holding a '/' breaks the Maven repository layout (feature/abc → feature-abc).
    // versionText applies it last, whatever the strategy: a custom strategy sees the real branch name (it may
    // e.g. drop a "feature/" prefix) and still cannot produce a version holding a '/'.
    BranchVersionMapper SLASH_TO_DASH = branch -> branch == null ? null : branch.replace('/', '-');

    // Case strategies (Locale.ROOT: no locale-specific rules such as the Turkish dotless i).
    BranchVersionMapper KEEP_CASE = branch -> branch;
    BranchVersionMapper LOWER = branch -> branch == null ? null : branch.toLowerCase(Locale.ROOT);
    BranchVersionMapper UPPER = branch -> branch == null ? null : branch.toUpperCase(Locale.ROOT);

    // Used when nothing is configured.
    BranchVersionMapper DEFAULT = KEEP_CASE;

    // The branch as written in a version: mapped by strategy, then '/' replaced by '-'.
    static String versionText(String branch, BranchVersionMapper strategy) {
        return (strategy != null ? strategy : DEFAULT).andThen(SLASH_TO_DASH).map(branch);
    }

    // Applies this mapping, then next.
    default BranchVersionMapper andThen(BranchVersionMapper next) {
        return branch -> next.map(map(branch));
    }
}
