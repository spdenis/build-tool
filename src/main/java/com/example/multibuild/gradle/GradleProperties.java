package com.example.multibuild.gradle;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Reads and edits gradle.properties files. Edits are line-based so comments, ordering and
// formatting of the rest of the file are preserved.
public final class GradleProperties {

    public static final String FILE_NAME = "gradle.properties";

    private GradleProperties() {}

    public static Map<String, String> read(Path file) {
        Map<String, String> result = new LinkedHashMap<>();
        if (file == null || !Files.isRegularFile(file)) return result;
        try {
            Properties p = new Properties();
            String text = Files.readString(file, StandardCharsets.UTF_8);
            if (text.startsWith("\uFEFF")) text = text.substring(1);   // byte order mark
            p.load(new StringReader(text));
            for (String name : p.stringPropertyNames()) result.put(name, p.getProperty(name).trim());
            return result;
        } catch (IOException e) {
            throw new RuntimeException("Failed to read " + file, e);
        }
    }

    // Sets key=value, replacing the existing entry or appending a new one (creating the file if
    // needed). Returns true when the file changed.
    public static boolean set(Path file, String key, String value) {
        try {
            String original = Files.isRegularFile(file) ? Files.readString(file, StandardCharsets.UTF_8) : "";
            String updated = set(original, key, value);
            if (updated.equals(original)) return false;
            Files.writeString(file, updated, StandardCharsets.UTF_8);
            return true;
        } catch (IOException e) {
            throw new RuntimeException("Failed to write " + file, e);
        }
    }

    // Removes every key entry (with its continuation lines). Returns true when the file changed.
    public static boolean remove(Path file, String key) {
        if (!Files.isRegularFile(file)) return false;
        try {
            String original = Files.readString(file, StandardCharsets.UTF_8);
            String updated = remove(original, key);
            if (updated.equals(original)) return false;
            Files.writeString(file, updated, StandardCharsets.UTF_8);
            return true;
        } catch (IOException e) {
            throw new RuntimeException("Failed to write " + file, e);
        }
    }

    static String remove(String content, String key) {
        Pattern entry = Pattern.compile("^\\uFEFF?[ \\t\\f]*" + Pattern.quote(key) + "(?:[ \\t\\f]*[=:]|[ \\t\\f]+|$).*");
        Matcher eolMatcher = Pattern.compile("\r\n|\r|\n").matcher(content);
        StringBuilder out = new StringBuilder();
        int from = 0;
        boolean continuation = false;
        while (true) {
            boolean found = eolMatcher.find();
            int end = found ? eolMatcher.start() : content.length();
            String line = content.substring(from, end);
            String eol = found ? eolMatcher.group() : "";
            boolean drop = continuation || entry.matcher(line).matches();
            // a line ending with an odd number of backslashes continues on the next one
            continuation = drop && endsWithOddBackslashes(line);
            if (!drop) out.append(line).append(eol);
            if (!found) break;
            from = eolMatcher.end();
        }
        return out.toString();
    }

    private static boolean endsWithOddBackslashes(String line) {
        int n = 0;
        for (int i = line.length() - 1; i >= 0 && line.charAt(i) == '\\'; i--) n++;
        return n % 2 == 1;
    }

    // The entry is found whatever its separator ("k=v", "k: v", "k v") and the file's line endings (LF / CRLF / CR,
    // leading byte order mark); a new entry uses the file's line ending.
    static String set(String content, String key, String value) {
        Pattern entry = Pattern.compile("^(\\uFEFF?[ \\t\\f]*" + Pattern.quote(key)
                + "(?:[ \\t\\f]*[=:][ \\t\\f]*|[ \\t\\f]+))(.*?)[ \\t\\f]*$");
        // lines with their terminators: LF, CRLF or a lone CR (all line ends of a .properties file)
        List<String> lines = new ArrayList<>();
        List<String> ends = new ArrayList<>();
        Matcher eolMatcher = Pattern.compile("\r\n|\r|\n").matcher(content);
        int from = 0;
        while (eolMatcher.find()) {
            lines.add(content.substring(from, eolMatcher.start()));
            ends.add(eolMatcher.group());
            from = eolMatcher.end();
        }
        lines.add(content.substring(from));
        ends.add("");
        boolean found = false;
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            Matcher m = entry.matcher(line);
            if (m.matches()) {
                found = true;
                if (!m.group(2).equals(value)) line = m.group(1) + value;
            }
            out.append(line).append(ends.get(i));
        }
        if (found) return out.toString();
        String eol = content.contains("\r\n") ? "\r\n" : content.contains("\n") ? "\n" : content.contains("\r") ? "\r" : "\n";
        String prefix = content.isEmpty() || content.endsWith("\n") || content.endsWith("\r") ? content : content + eol;
        return prefix + key + "=" + value + eol;
    }
}
