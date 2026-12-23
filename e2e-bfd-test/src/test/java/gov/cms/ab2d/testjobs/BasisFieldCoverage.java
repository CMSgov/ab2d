package gov.cms.ab2d.testjobs;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.fhirpath.IFhirPath;
import gov.cms.ab2d.testjobs.DataDictionary.Field;
import org.hl7.fhir.r4.model.Address;
import org.hl7.fhir.r4.model.BackboneElement;
import org.hl7.fhir.r4.model.Base;
import org.hl7.fhir.r4.model.CodeableConcept;
import org.hl7.fhir.r4.model.Coding;
import org.hl7.fhir.r4.model.ExplanationOfBenefit;
import org.hl7.fhir.r4.model.Extension;
import org.hl7.fhir.r4.model.HumanName;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.Period;
import org.hl7.fhir.r4.model.Property;
import org.hl7.fhir.r4.model.Resource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Compares Basis ExplanationOfBenefits against AB2D's v3 data dictionary.
 * Does the comparison of eobs against the supplied data dictionary
 *
 */
public class BasisFieldCoverage {

    /** we only want the actual path component */
    private static final Pattern VALUE_TRANSFORM = Pattern.compile(
            "\\.(substring|toString|first|last|single|trim|upper|lower)\\([^()]*\\)$");

    /** choice values (e.g. serviced[x]) have to be resolved as "serviced.ofType(x)" so we have to pull out the type */
    static final Pattern CHOICE_NAME = Pattern.compile(
            "\\.(value|serviced|location|timing|diagnosis|procedure)"
                    + "(Date|DateTime|String|Boolean|Period|CodeableConcept|Reference|Quantity|Identifier|Coding|Address|Money)\\b");
    private static final Set<String> PRIMITIVES = Set.of("Date", "DateTime", "String", "Boolean");

    public record Overshare(String signature, String kind, Set<ClaimType> claimTypes, int count, String sample) { }

    public record Report(Map<ClaimType, Integer> claimsByType, List<Overshare> overshare,
                         Map<String, Set<ClaimType>> undershare) { }

    private final IFhirPath fhirPath = FhirContext.forR4Cached().newFhirPath();
    private final List<Field> fields;
    private final Map<String, String> pathErrors = new TreeMap<>();

    public BasisFieldCoverage(List<Field> fields) {
        this.fields = fields;
    }

    /** Paths that failed to evaluate */
    public Map<String, String> pathErrors() {
        return pathErrors;
    }

    // converts a dictionary path to a valid HAPI path
    // first we trim trailing function calls
    // then we replace typed choices
    // note that primitive types aren't capitalized (valueDateTime & dateTime vs valueQuantity & Quantity)
    private static String toHapiPath(String path) {
        String trimmed = VALUE_TRANSFORM.matcher(path).replaceFirst("").replace("%root", "%resource");
        return CHOICE_NAME.matcher(trimmed).replaceAll(m -> {
            String type = PRIMITIVES.contains(m.group(2))
                    ? Character.toLowerCase(m.group(2).charAt(0)) + m.group(2).substring(1) : m.group(2);
            // engine expects value[x] to be value.ofType(x)
            return "." + m.group(1) + ".ofType(" + type + ")";
        });
    }

    public Report check(List<ExplanationOfBenefit> eobs) {
        Map<ClaimType, Integer> claimsByType = new EnumMap<>(ClaimType.class);
        Map<String, OverAcc> overshare = new TreeMap<>();

        for (ExplanationOfBenefit eob : eobs) {
            ClaimType type = ClaimType.of(eob);
            claimsByType.merge(type, 1, Integer::sum);

            // This is the undersharing portion of the check
            // first we filter the dictionary for this claim type
            // if the field is valid for this claim type, it's authorized
            // if the field exists on this eob, it's matched
            // if it's matched and authorized, add it to matchedTypes so we can determine undersharing later
            Set<Base> authorized = Collections.newSetFromMap(new IdentityHashMap<>());
            Set<Base> otherTypes = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Field field : fields) {
                boolean isAuthorized = field.claimTypes().contains(type);
                for (Base base : evaluate(eob, field)) {
                    collect(base, isAuthorized ? authorized : otherTypes);
                }
            }

            // this is the oversharing portion of the check
            // walk the leaves, check if the fields are authorized
            // note that data associated with each leaf (owners/unit/key) are considered authorized as well
            // sort of complicated so here's an example:
            /*
             * Following element is in the eob:
             *
             * supportingInfo[0]                          ← owner
             * ├─ sequence = 3                            ← unit, key, leaf
             * ├─ category.coding[0]                      ← unit, key
             * │    ├─ system = ".../sys"                 ← leaf
             * │    ├─ code   = "CLM_RCVD_DT"             ← leaf
             * │    └─ display= "Claim Received Date"     ← leaf
             * └─ timingDate = xxxx-xx-xx                 ← unit, leaf
             *
             *  but only `supportingInfo.where(category.coding.code = 'CLM_RCVD_DT').timingDate` is in the dictionary.
             *  So... we are going to walk the leaves, we'll end up visiting this element 5 times
             *  Is the sequence value, 3, an overshare? According to a strict interpretation, yes
             *  But we can't have a supportingInfo element without a sequence field, so it has to get brought along
             *
             *  TODO: One thing we have probably should decide on is whether it's okay to ignore cardinality in this case
             *  It might be true that required fields can be brought along with their dictionary-allowed relatives
             *  but non-required fields (cardinality 0...x), maybe not so
             *  Or it could be the case that we want the dictionary to be very very strict and not allow any pulling in
             *  A stricter interpretation would use the actual structureDefinition
             *  Here, it just defines a set of "keys" which are just fields that are required for fields on the eobs
             */
            List<Leaf> leaves = new ArrayList<>();
            walk(eob, "ExplanationOfBenefit", null, null, eob, false, leaves);
            Set<Base> coveredUnits = Collections.newSetFromMap(new IdentityHashMap<>());
            Set<Base> coveredOwners = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Leaf leaf : leaves) {
                if (authorized.contains(leaf.value())) {
                    coveredUnits.add(leaf.unit());
                    if (!leaf.key()) {
                        coveredOwners.add(leaf.owner());
                    }
                }
            }
            // if a leaf is not part of a covered unit and isn't a key element, it's uncovered (overshared)
            List<Leaf> uncoveredLeaves = leaves.stream()
                    .filter(l -> !coveredUnits.contains(l.unit()) && !(l.key() && coveredOwners.contains(l.owner())))
                    .toList();
            // Keys of an uncovered element only get reported if nothing else does to avoid clutter
            Set<Base> reportedOwners = Collections.newSetFromMap(new IdentityHashMap<>());
            uncoveredLeaves.stream().filter(l -> !l.key()).forEach(l -> reportedOwners.add(l.owner()));
            Map<Base, List<Leaf>> uncovered = new IdentityHashMap<>();
            for (Leaf leaf : uncoveredLeaves) {
                if (!(leaf.key() && reportedOwners.contains(leaf.owner()))) {
                    uncovered.computeIfAbsent(leaf.unit(), _ -> new ArrayList<>()).add(leaf);
                }
            }
            for (List<Leaf> unit : uncovered.values()) {
                Leaf first = unit.getFirst();
                String kind = unit.stream().anyMatch(l -> otherTypes.contains(l.value()))
                        ? "other claim types only" : "not in dictionary";
                Leaf sample = unit.stream().filter(l -> l.path().endsWith(".value")).findFirst()
                        .or(() -> unit.stream().filter(l -> l.path().endsWith(".code")).findFirst())
                        .orElse(first);
                overshare.computeIfAbsent(first.unitPath() + "\u0000" + kind, _ -> new OverAcc(first.unitPath(), kind))
                        .add(type, sample.value().primitiveValue());
            }
        }

        return new Report(claimsByType, overshare.values().stream().map(OverAcc::toOvershare).toList(),
                absent(fields, eobs));
    }

    /**
     * For each field, check if it is present in the eobs. Returns the pair of <field, set(claimTypes)> for each
     * field, which indicates which claimTypes the field is absent from.
     */
    public Map<String, Set<ClaimType>> absent(List<Field> dictionary, List<ExplanationOfBenefit> eobs) {
        Map<String, Set<ClaimType>> found = new HashMap<>();
        Set<ClaimType> sampled = EnumSet.noneOf(ClaimType.class);
        for (ExplanationOfBenefit eob : eobs) {
            ClaimType type = ClaimType.of(eob);
            sampled.add(type);
            for (Field field : dictionary) {
                Set<ClaimType> foundFor = found.computeIfAbsent(field.name(), _ -> EnumSet.noneOf(ClaimType.class));
                if (field.claimTypes().contains(type) && !foundFor.contains(type)
                        && evaluate(eob, field).stream().anyMatch(BasisFieldCoverage::hasValue)) {
                    foundFor.add(type);
                }
            }
        }

        Map<String, Set<ClaimType>> out = new TreeMap<>();
        for (Field field : dictionary) {
            Set<ClaimType> missing = EnumSet.copyOf(sampled);
            missing.retainAll(field.claimTypes());
            missing.removeAll(found.get(field.name()));
            if (!missing.isEmpty()) {
                out.computeIfAbsent(field.name(), _ -> EnumSet.noneOf(ClaimType.class)).addAll(missing);
            }
        }
        return out;
    }

    private List<Base> evaluate(ExplanationOfBenefit eob, Field field) {
        String path = toHapiPath(field.path());
        try {
            return fhirPath.evaluate(eob, path, Base.class);
        } catch (Exception e) {
            pathErrors.putIfAbsent(field.name(), path + " -> " + e.getMessage());
            return List.of();
        }
    }

    private static boolean hasValue(Base base) {
        return !base.isPrimitive() || base.hasPrimitiveValue();
    }

    /** Adds the element and everything beneath it. */
    private static void collect(Base base, Set<Base> into) {
        if (!into.add(base)) {
            return;
        }
        for (Property property : base.children()) {
            for (Base child : property.getValues()) {
                collect(child, into);
            }
        }
    }

    /**
     * Starting at the backbone element (owner), anything one level down is a "unit". Every leaf is part of a unit
     * Some units are just a leaf and nothing else. Some units contain a couple of leafs (e.g. coding -> code/display/system)
     * Keys are a set of common units that define something about the owner, and if a leaf is a key, it shouldn't be
     * considered for overshare.
     */
    private record Leaf(Base value, String path, Base unit, String unitPath, Base owner, boolean key) { }

    // this is sort of a hack, but it keeps common structural leaves from counting as overshare
    private static final Set<String> KEY_NAMES = Set.of("id", "sequence", "category", "role");

    /**
     * recursive walk over a base resource which outputs all the leaves
     */
    private static void walk(Base base, String path, Base unit, String unitPath, Base owner, boolean key, List<Leaf> out) {
        if (base.isPrimitive() && base.hasPrimitiveValue()) {
            out.add(new Leaf(base, path, unit, unitPath, owner, key));
        }
        for (Property property : base.children()) {
            String name = property.getName().replace("[x]", "");
            for (Base child : property.getValues()) {
                String childPath = path + "." + name + discriminator(name, child);
                if (child instanceof BackboneElement || child instanceof Resource) {
                    walk(child, childPath, null, null, child, false, out);
                } else if (unit == null) {
                    boolean childKey = KEY_NAMES.contains(name) || name.endsWith("Sequence");
                    walk(child, childPath, child, childPath, owner, childKey, out);
                } else if (child instanceof Extension || (child instanceof Coding && base == unit && base instanceof CodeableConcept)
                        || base instanceof Period || base instanceof Address || base instanceof HumanName) {
                    walk(child, childPath, child, childPath, owner, key, out);
                } else {
                    walk(child, childPath, unit, unitPath, owner, key, out);
                }
            }
        }
    }

    /**
     * separate the slices by a discriminatory property for reporting
     */
    private static String discriminator(String name, Base child) {
        String key = switch (child) {
            case ExplanationOfBenefit.SupportingInformationComponent si -> firstCode(si.getCategory().getCoding());
            case ExplanationOfBenefit.AdjudicationComponent adj -> firstCode(adj.getCategory().getCoding());
            case ExplanationOfBenefit.TotalComponent total -> firstCode(total.getCategory().getCoding());
            case ExplanationOfBenefit.CareTeamComponent ct -> firstCode(ct.getRole().getCoding());
            case Identifier id -> id.getSystem();
            case Coding coding -> coding.getSystem();
            case Extension ext -> ext.getUrl();
            case Resource res when "contained".equals(name) -> res.fhirType();
            default -> null;
        };
        return key == null ? "" : "[" + key + "]";
    }

    private static String firstCode(List<Coding> codings) {
        return codings.isEmpty() ? null : codings.getFirst().getCode();
    }

    /**
     * Accumulator for overshared values to make it easier to report
     */
    private static final class OverAcc {
        private final String signature;
        private final String kind;
        private final Set<ClaimType> claimTypes = EnumSet.noneOf(ClaimType.class);
        private int count;
        private String sample;

        OverAcc(String signature, String kind) {
            this.signature = signature;
            this.kind = kind;
        }

        void add(ClaimType claimType, String value) {
            claimTypes.add(claimType);
            count++;
            if (sample == null) {
                sample = value;
            }
        }

        Overshare toOvershare() {
            return new Overshare(signature, kind, claimTypes, count, sample);
        }
    }
}
