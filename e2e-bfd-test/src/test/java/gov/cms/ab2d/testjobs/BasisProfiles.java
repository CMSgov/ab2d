package gov.cms.ab2d.testjobs;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.parser.IParser;
import gov.cms.ab2d.testjobs.DataDictionary.Field;
import org.hl7.fhir.r4.model.CodeableConcept;
import org.hl7.fhir.r4.model.Coding;
import org.hl7.fhir.r4.model.ElementDefinition;
import org.hl7.fhir.r4.model.PrimitiveType;
import org.hl7.fhir.r4.model.StructureDefinition;
import org.hl7.fhir.r4.model.Type;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Does the static analysis of a profile vs the data dictionary
 * The profiles are copied from the hl7.fhir.us.carin-bb package
 */
public class BasisProfiles {

    private static final String ROOT = "ExplanationOfBenefit";

    private record Profile(Set<ClaimType> claimTypes, Map<String, ElementDefinition> elements) { }

    private final List<Profile> profiles = new ArrayList<>();

    public BasisProfiles() throws IOException {
        IParser parser = FhirContext.forR4Cached().newJsonParser();
        for (Map.Entry<String, Set<ClaimType>> entry : ClaimType.byBasisProfile().entrySet()) {
            String file = "/carin-bb/StructureDefinition-C4BB-ExplanationOfBenefit-" + entry.getKey() + "-Basis.json";
            try (InputStream in = BasisProfiles.class.getResourceAsStream(file)) {
                Map<String, ElementDefinition> elements = new LinkedHashMap<>();
                parser.parseResource(StructureDefinition.class, in).getSnapshot().getElement()
                        .forEach(e -> elements.put(e.getId(), e));
                profiles.add(new Profile(entry.getValue(), elements));
            }
        }
    }

    /**
     * Finds required elements (cardinality 1 or higher) that are not in the dictionary.
     * Children of a required element are ignored to reduce clutter
     */
    public Map<String, Set<ClaimType>> requiredNotShared(List<Field> fields) {
        Map<String, Set<ClaimType>> out = new TreeMap<>();
        for (Profile profile : profiles) {
            List<Field> shared = applicable(fields, profile);
            Set<String> requiredPaths = profile.elements().values().stream()
                    .filter(e -> e.getMin() > 0 && !e.getId().contains(":"))
                    .map(BasisProfiles::path).collect(Collectors.toSet());
            for (ElementDefinition element : profile.elements().values()) {
                String id = element.getId();
                String last = id.substring(id.lastIndexOf('.') + 1);
                boolean skip = element.getMin() < 1 || !id.contains(".")
                        // a type slice (timing[x]:timingPeriod) repeats its choice element
                        || last.contains("[x]:")
                        // inside a slice, an element every entry requires is listed once without the slice
                        || (id.contains(":") && !last.contains(":") && requiredPaths.contains(path(element)));
                if (skip) {
                    continue;
                }
                String parent = id.substring(0, id.lastIndexOf('.'));
                if ((parent.equals(ROOT) || reaches(shared, profile.elements().get(parent), profile))
                        && !reaches(shared, element, profile)) {
                    out.computeIfAbsent(id, _ -> EnumSet.noneOf(ClaimType.class)).addAll(profile.claimTypes());
                }
            }
        }
        return out;
    }

    /** finds dictionary rows which aren't in the profile */
    public Map<String, Set<ClaimType>> notInProfile(List<Field> fields) {
        Map<String, Set<ClaimType>> out = new TreeMap<>();
        for (Profile profile : profiles) {
            Map<String, ElementDefinition> byPath = profile.elements().values().stream()
                    .filter(e -> !e.getId().contains(":"))
                    .collect(Collectors.toMap(BasisProfiles::path, e -> e));
            for (Field field : applicable(fields, profile)) {
                if (!defined(DataDictionary.elementPath(field.path()), byPath)) {
                    Set<ClaimType> types = EnumSet.copyOf(field.claimTypes());
                    types.retainAll(profile.claimTypes());
                    out.computeIfAbsent(field.name(), _ -> EnumSet.noneOf(ClaimType.class)).addAll(types);
                }
            }
        }
        return out;
    }

    private static List<Field> applicable(List<Field> fields, Profile profile) {
        return fields.stream().filter(f -> f.claimTypes().stream().anyMatch(profile.claimTypes()::contains)).toList();
    }

    /** Profile path without choice markers */
    private static String path(ElementDefinition element) {
        return element.getPath().replace("[x]", "");
    }

    /**
     * Check that the path in the data dictionary has a defined counterpart in the profile.
     * Example: profile defines ExplanationOfBenefit.item.productOrService.coding.code
     * Check `item` -> it's in the profile and a backbone element, keep going
     * Check `productOrService` -> it's in the profile, but it's a CodeableConcept, we can stop here
     * This lets us check if an element in the data dictionary is also in the profile
     * We don't need to check inside dataTypes, the profile doesn't define them. This is why we don't keep going
     * after CodeableConcept (we would just end up checking `coding` datatype paths and waste time)
     */
    private static boolean defined(String path, Map<String, ElementDefinition> byPath) {
        String parent = ROOT;
        for (String step : path.substring(ROOT.length() + 1).split("\\.")) {
            boolean listsChildren = parent.equals(ROOT)
                    || byPath.get(parent).getType().stream().anyMatch(t -> "BackboneElement".equals(t.getCode()));
            if (!listsChildren) {
                return true;
            }
            parent = parent + "." + step;
            if (!byPath.containsKey(parent)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Helper for answering whether a required profile element is within or above a data dictionary field
     * For example, if our element is `item.productOrService`, we walk the data dictionary and
     * find `ExplanationOfBenefit.item.productOrService.coding.code`, so we "reach" `item.productOrService`.
     * The same is not true for e.g. `item.sequence` because the profile requires it, but the dictionary doesn't have it
     * or go "through" it. "Through" here meaning how the dictionary doesn't explicitly define `productOrService` but
     * does define an element that's "below" it, making it covered by default.
     */
    private static boolean reaches(List<Field> fields, ElementDefinition element, Profile profile) {
        String path = path(element);
        List<Set<String>> slices = sliceValues(element.getId(), profile);
        return fields.stream().anyMatch(f -> {
            String reached = DataDictionary.elementPath(f.path());
            return (reached.equals(path) || reached.startsWith(path + "."))
                    && slices.stream().allMatch(values -> values.stream().anyMatch(v -> f.path().contains("'" + v + "'")));
        });
    }

    /**
     * Helper for aggregating slices and their values
     * Example:  ExplanationOfBenefit.identifier:uniqueclaimid.type
     * `uniqueclaimid` is a slice. We want each code/url the profile fixes for it.
     * Find the children of the slice:
     * ...identifier:uniqueclaimid.type  patternCodeableConcept {system: …/C4BBIdentifierType, code: uc}
     * ...identifier:uniqueclaimid.value (no pattern)
     * We grab the code, so we end up with [{'uc'}] in this case.
     * This set of values can be used later to check if a profile element is covered in the data dictionary
     */
    private static List<Set<String>> sliceValues(String id, Profile profile) {
        List<Set<String>> out = new ArrayList<>();
        StringBuilder prefix = new StringBuilder();
        for (String step : id.split("\\.")) {
            prefix.append(prefix.isEmpty() ? "" : ".").append(step);
            if (step.contains(":") && !step.contains("[x]:")) {
                String slice = prefix.toString();
                Set<String> values = new HashSet<>();
                profile.elements().values().stream()
                        .filter(e -> e.getId().startsWith(slice + "."))
                        .flatMap(e -> Stream.concat(values(e.getPattern()), values(e.getFixed())))
                        .forEach(values::add);
                out.add(values);
            }
        }
        return out;
    }

    /**
     * Converts a pattern[x]/fixed[x] into strings that a filter would be using.
     * CodeableConcept, Coding, and primitives return values, otherwise nothing
     * Examples from the profiles:
     *  identifier:uniqueclaimid.type patternCodeableConcept {coding: [{system: …/C4BBIdentifierType, code: uc}]} -> [uc]
     *  supportingInfo:patientweight.value[x].unit patternString "[lb_av]" -> [[lb_av]]
     *  supportingInfo:patientweight.value[x].system patternUri "http://unitsofmeasure.org" -> [http://unitsofmeasure.org]
     *  identifier:uniqueclaimid.value has no pattern or fixed value -> []
     */
    private static Stream<String> values(Type value) {
        Stream<String> out = switch (value) {
            case CodeableConcept concept -> concept.getCoding().stream().map(Coding::getCode);
            case Coding coding -> Stream.of(coding.getCode());
            case PrimitiveType<?> primitive -> Stream.of(primitive.getValueAsString());
            case null, default -> Stream.empty();
        };
        return out.filter(Objects::nonNull);
    }
}
