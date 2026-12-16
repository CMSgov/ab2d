package gov.cms.ab2d.worker.processor.newbe.model;

import gov.cms.ab2d.worker.processor.newbe.client.NewbeClientUtils;
import lombok.Builder;
import lombok.Getter;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * AB2D-specific parameters used to build a NEWBE {@link NewbeSharedExportRequest} object
 * See {@link NewbeClientUtils#sharedExportRequest(Ab2dSharedExportRequest)}
 */
@Builder
@Getter
public class Ab2dSharedExportRequest {
	// This will be removed in the future -- used for generating test output files
	@Builder.Default
	List<String> mbis = new ArrayList<>();

	// Optional
	OffsetDateTime since;

	// Optional - Used to populate '_typeFilter' parameter
	String serviceDate;

	// Tracking ID (will likely be the AB2D job ID)
	@Builder.Default
	String trackingId = UUID.randomUUID().toString();

	// This will represent the original AB2D request URI by a client
	@Builder.Default
	String sourceQuery = "https://dev.ab2d.cms.gov/api/v3/fhir/Patient/$export?_type=ExplanationOfBenefit&newbe-test=true";

	@Builder.Default
	String system = "AB2D";
}
