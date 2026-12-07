package com.example.multibuild.service;

import com.example.multibuild.model.ReleaseBump;

import java.util.Collection;
import java.util.Comparator;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Release versions of externally versioned Gradle repos: <numeric core>[<suffix>], e.g. 1.2.3 or 1.2.3_A1.
// The suffix shape is a regex (release.version.suffix-pattern) ending with a number.
//   minor: 1.2.3 → 1.3.0, 1.2.3_A1 → 1.2.3_A2 (with a suffix only its number goes up)
//   major: 1.2.3 → 2.0.0, 1.2.3_A5 → 2.0.0 (the suffix is dropped)
// Versions are ordered segment by segment, numbers as numbers; a version without suffix comes before the same core
// with one: 1.2.3 < 1.2.3_A9 < 1.2.3_A10 < 1.4.0.
public final class ReleaseVersions {

    public static final String DEFAULT_SUFFIX_PATTERN = "_[A-Za-z]+\\d+";

    private static final Pattern TRAILING_NUMBER = Pattern.compile("^(.*?)(\\d+)$");

    private final Pattern version;

    public ReleaseVersions(String suffixPattern) {
        String suffix = suffixPattern == null || suffixPattern.isBlank() ? DEFAULT_SUFFIX_PATTERN : suffixPattern;
        this.version = Pattern.compile("^(\\d+(?:\\.\\d+)*)(" + suffix + ")?$");
    }

    public boolean matches(String v) {
        return v != null && version.matcher(v.trim()).matches();
    }

    // The highest version of the shape among the given ones; others (snapshots, branch versions, ...) are ignored.
    public Optional<String> latest(Collection<String> versions) {
        return versions.stream().map(String::trim).filter(this::matches).max(comparator());
    }

    public String next(String latest, ReleaseBump bump) {
        Matcher m = version.matcher(latest.trim());
        if (!m.matches()) {
            throw new IllegalArgumentException("Not a release version: '" + latest + "'");
        }
        String[] core = m.group(1).split("\\.");
        String suffix = m.group(2);
        if (bump == ReleaseBump.MAJOR) {
            long[] next = new long[core.length];
            next[0] = Long.parseLong(core[0]) + 1;
            return join(next);
        }
        if (suffix != null) {
            Matcher t = TRAILING_NUMBER.matcher(suffix);
            if (!t.matches()) {
                throw new IllegalArgumentException("Suffix of '" + latest + "' does not end with a number");
            }
            String digits = t.group(2);
            String n = String.valueOf(Long.parseLong(digits) + 1);
            if (digits.startsWith("0") && n.length() < digits.length()) {
                n = "0".repeat(digits.length() - n.length()) + n;   // keep zero padding: _A09 → _A10, _A01 → _A02
            }
            return m.group(1) + t.group(1) + n;
        }
        long[] next = new long[Math.max(core.length, 2)];
        next[0] = Long.parseLong(core[0]);
        next[1] = (core.length > 1 ? Long.parseLong(core[1]) : 0) + 1;
        return join(next);
    }

    public Comparator<String> comparator() {
        return this::compare;
    }

    int compare(String a, String b) {
        Matcher x = version.matcher(a.trim()), y = version.matcher(b.trim());
        if (!x.matches() || !y.matches()) throw new IllegalArgumentException("Not release versions: " + a + ", " + b);
        String[] xc = x.group(1).split("\\."), yc = y.group(1).split("\\.");
        for (int i = 0; i < Math.max(xc.length, yc.length); i++) {
            long xi = i < xc.length ? Long.parseLong(xc[i]) : 0;
            long yi = i < yc.length ? Long.parseLong(yc[i]) : 0;
            if (xi != yi) return Long.compare(xi, yi);
        }
        String xs = x.group(2), ys = y.group(2);
        if (xs == null || ys == null) return xs == null ? (ys == null ? 0 : -1) : 1;
        Matcher xt = TRAILING_NUMBER.matcher(xs), yt = TRAILING_NUMBER.matcher(ys);
        if (!xt.matches() || !yt.matches()) return xs.compareTo(ys);
        int prefix = xt.group(1).compareTo(yt.group(1));
        if (prefix != 0) return prefix;
        return new java.math.BigInteger(xt.group(2)).compareTo(new java.math.BigInteger(yt.group(2)));
    }

    private static String join(long[] parts) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('.');
            sb.append(parts[i]);
        }
        return sb.toString();
    }
}
