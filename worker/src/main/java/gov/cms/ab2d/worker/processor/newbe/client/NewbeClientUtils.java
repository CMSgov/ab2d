package gov.cms.ab2d.worker.processor.newbe.client;

import gov.cms.ab2d.worker.processor.newbe.model.Ab2dSharedExportRequest;
import gov.cms.ab2d.worker.processor.newbe.model.NewbeSharedExportRequest;
import lombok.val;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;


public class NewbeClientUtils {

	private static final String EXPLANATION_OF_BENEFIT = "ExplanationOfBenefit";
	private static final String V3 = "v3";
	private static final String SINCE_PARAM = "_since";
	private static final String TYPE_FILTER_PARAM = "_typeFilter";
	private static final String SERVICE_DATE = "service-date";

	/**
	 * Utility for converting {@link Ab2dSharedExportRequest} to {@link NewbeSharedExportRequest}
	 */
	public static NewbeSharedExportRequest sharedExportRequest(final Ab2dSharedExportRequest from) {
		val filters = new ArrayList<NewbeSharedExportRequest.NewbeFilter>();
		if (from.getSince() != null) {
			filters.add(new NewbeSharedExportRequest.Filter(SINCE_PARAM, from.getSince()));
		}
		if (from.getServiceDate() != null) {
			val typeFilterValue = new NewbeSharedExportRequest.TypeFilter.TypeFilterValue(
				EXPLANATION_OF_BENEFIT,
				List.of(new NewbeSharedExportRequest.TypeFilter.QueryParameters(SERVICE_DATE, from.getServiceDate()))
			);
			filters.add(new NewbeSharedExportRequest.TypeFilter(TYPE_FILTER_PARAM, typeFilterValue));
		}

		val query = new NewbeSharedExportRequest.Query(from.getMbis(), List.of(EXPLANATION_OF_BENEFIT), filters);
		return new NewbeSharedExportRequest(from.getSourceQuery(), from.getSystem(), from.getTrackingId(), V3, List.of(query));
	}

	public static String encodeBasicAuth(String clientId, String clientSecret) {
		val auth = "%s:%s".formatted(clientId, clientSecret);
		return Base64.getEncoder().encodeToString(auth.getBytes(StandardCharsets.UTF_8));
	}
}
