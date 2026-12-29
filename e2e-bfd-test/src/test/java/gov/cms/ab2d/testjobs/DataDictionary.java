package gov.cms.ab2d.testjobs;

import org.yaml.snakeyaml.Yaml;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Class for containing the AB2D/BFD dictionaries so that they're both in the same format before comparison
 */
public final class DataDictionary {

    public record Field(String name, Set<ClaimType> claimTypes, String path) { }

    /**
     * A row with no row in the other dictionary for the same path.
     * sameElement defines a list of paths which point at the same element, but with a different path (e.g. different filter)
     */
    public record Mismatch(String name, Set<ClaimType> claimTypes, boolean pathFound, String path,
                           Set<String> sameElement) { }

    /** BFD writes a field with multiple entries as one joined by "or" */
    private static final Pattern TOP_LEVEL_OR = Pattern.compile("\\s+or\\s+(?=ExplanationOfBenefit\\.)");

    private DataDictionary() { }

    public static List<Field> readAb2d(InputStream csv) throws IOException {
        List<Field> out = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(csv, StandardCharsets.UTF_8))) {
            reader.readLine();
            String line;
            while ((line = reader.readLine()) != null) {
                List<String> cols = splitCsv(line);
                String path = cols.get(2);
                if (!path.startsWith("ExplanationOfBenefit")) {
                    continue;
                }
                String types = cols.get(1);
                Set<ClaimType> claimTypes = types.isBlank() || types.equals("ALL")
                        ? EnumSet.allOf(ClaimType.class) : ClaimType.named(List.of(types.split(",")));
                out.add(new Field(cols.get(0), claimTypes, path));
            }
        }
        return out;
    }

    /** BFD's ExplanationOfBenefit dictionary, limited to the NCH fields it sends in the Basis profiles. */
    public static List<Field> readBfd(InputStream yaml) {
        List<Map<String, Object>> entries = new Yaml().load(yaml);
        return entries.stream()
                .filter(e -> e.get("fhirPath") != null
                        && strings(e, "profiles").contains("Basis") && strings(e, "sources").contains("NCH"))
                .flatMap(e -> TOP_LEVEL_OR.splitAsStream((String) e.get("fhirPath"))
                        .map(path -> new Field((String) e.get("inputPath"),
                                ClaimType.named(strings(e, "appliesTo")), path.strip())))
                .toList();
    }

    /** Rows of `from` that `other` has no row for */
    public static List<Mismatch> missingFrom(List<Field> from, List<Field> other) {
        Map<String, Set<ClaimType>> otherTypes = new HashMap<>();
        other.forEach(f -> otherTypes.computeIfAbsent(normalize(f.path()), _ -> EnumSet.noneOf(ClaimType.class))
                .addAll(f.claimTypes()));
        // other's rows whose path isn't in from, by the element they point at
        Set<String> fromPaths = new HashSet<>();
        from.forEach(f -> fromPaths.add(normalize(f.path())));
        Map<String, Set<String>> otherByElement = new HashMap<>();
        other.stream().filter(f -> !fromPaths.contains(normalize(f.path())))
                .forEach(f -> otherByElement.computeIfAbsent(elementPath(f.path()), _ -> new TreeSet<>()).add(f.name()));

        Map<String, Mismatch> out = new TreeMap<>();
        for (Field field : from) {
            Set<ClaimType> theirs = otherTypes.get(normalize(field.path()));
            Set<ClaimType> missing = EnumSet.copyOf(field.claimTypes());
            if (theirs != null) {
                missing.removeAll(theirs);
            }
            if (!missing.isEmpty()) {
                out.merge(field.name() + "\u0000" + field.path(),
                        new Mismatch(field.name(), missing, theirs != null, field.path(), theirs != null ? Set.of()
                                : otherByElement.getOrDefault(elementPath(field.path()), Set.of())),
                        (a, b) -> {
                            a.claimTypes().addAll(b.claimTypes());
                            return a;
                        });
            }
        }
        return List.copyOf(out.values());
    }

    /**
     * clean the fhirPath, e.g.: ("supportingInfo.where(...).timingDate" -> "supportingInfo.timing").
     */
    public static String elementPath(String fhirPath) {
        StringBuilder out = new StringBuilder();
        int depth = 0;
        for (char c : fhirPath.toCharArray()) {
            if (c == '(' && depth == 0) {
                // drops the function name along with its arguments
                out.setLength(out.lastIndexOf("."));
            }
            if (c == '(' || c == '[') {
                depth++;
            } else if (c == ')' || c == ']') {
                depth--;
            } else if (depth == 0) {
                out.append(c);
            }
        }
        return BasisFieldCoverage.CHOICE_NAME.matcher(out).replaceAll(".$1");
    }

    private static String normalize(String path) {
        return path.replaceAll("\\s", "").replace('"', '\'');
    }

    @SuppressWarnings("unchecked")
    private static List<String> strings(Map<String, Object> entry, String key) {
        return (List<String>) entry.getOrDefault(key, List.of());
    }

    private static List<String> splitCsv(String line) {
        List<String> cols = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '"') {
                if (quoted && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    cur.append('"');
                    i++;
                } else {
                    quoted = !quoted;
                }
            } else if (ch == ',' && !quoted) {
                cols.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(ch);
            }
        }
        cols.add(cur.toString());
        return cols;
    }
}
