package gov.cms.ab2d.testjobs;

import org.hl7.fhir.r4.model.ExplanationOfBenefit;

import java.util.Arrays;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Claim types with names from AB2D/BFD dictionaries, codes BFD sends, and the basis profile it conforms to
 */
public enum ClaimType {
    CARRIER("Carrier", "Professional-NonClinician", "71", "72"),
    DME("DME", "Professional-NonClinician", "81", "82"),
    HHA("HHA", "Inpatient-Institutional", "10"),
    HOSPICE("Hospice", "Inpatient-Institutional", "50"),
    INPATIENT("Inpatient", "Inpatient-Institutional", "60", "61"),
    OUTPATIENT("Outpatient", "Outpatient-Institutional", "40"),
    SNF("SNF", "Inpatient-Institutional", "20", "30");

    private static final String CLM_TYPE_SYSTEM = "https://bluebutton.cms.gov/fhir/CodeSystem/CLM-TYPE-CD";

    private final String dictionaryName;
    private final String basisProfile;
    private final List<String> codes;

    ClaimType(String dictionaryName, String basisProfile, String... codes) {
        this.dictionaryName = dictionaryName;
        this.basisProfile = basisProfile;
        this.codes = List.of(codes);
    }

    public String basisProfile() {
        return basisProfile;
    }

    @Override
    public String toString() {
        return dictionaryName;
    }

    public static ClaimType of(ExplanationOfBenefit eob) {
        return eob.getType().getCoding().stream()
                .filter(c -> CLM_TYPE_SYSTEM.equals(c.getSystem()))
                .flatMap(c -> Arrays.stream(values()).filter(t -> t.codes.contains(c.getCode())))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("No NCH claim type on EOB " + eob.getIdPart()));
    }

    /** Claim types by their names in a data dictionary */
    public static Set<ClaimType> named(Collection<String> names) {
        Set<ClaimType> out = EnumSet.noneOf(ClaimType.class);
        for (String name : names) {
            out.add(Arrays.stream(values()).filter(t -> t.dictionaryName.equals(name.strip())).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Unknown claim type " + name)));
        }
        return out;
    }

    /** Basis profile name -> the claim types sent with it */
    public static Map<String, Set<ClaimType>> byBasisProfile() {
        return Arrays.stream(values()).collect(Collectors.groupingBy(ClaimType::basisProfile, TreeMap::new,
                Collectors.toCollection(() -> EnumSet.noneOf(ClaimType.class))));
    }
}
