package gov.cms.ab2d.worker.processor.newbe.model;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

/*
	This represents the request body sent to <newbe-base-url>/api/v3/$shared-export
	Example:

	{
	  "source_query": "https://dev.ab2d.cms.gov/api/v3/fhir/Patient/$export?_type=ExplanationOfBenefit&newbe-test=true",
	  "system": "AB2D",
	  "tracking_id": "96d2bb63-7422-4823-82e2-98463f0f844b",
	  "version": "v3",
	  "queries": [
	    {
	      "mbis": [
	        "1S00EU7JJ00",
	        "1S00EU7JJ11",
	        "1S00EU7JJ18",
	        "1S00EU8EX75",
	        "1S00EU8EY44"
	      ],
	      "resource_types": [
	        "ExplanationOfBenefit"
	      ],
	      "filters": [
	        {
	          "name": "_since",
	          "value": "2026-10-16T10:46:09.174261-07:00"
	        },
	        {
	          "name": "_typeFilter",
	          "value": {
	            "resource_type": "ExplanationOfBenefit",
	            "query_parameters": [
	              {
	                "name": "service-date",
	                "value": "gt2026-02-10"
	              }
	            ]
	          }
	        }
	      ]
	    }
	  ]
	}

 */
public record NewbeSharedExportRequest(
	@JsonProperty("source_query") String sourceQuery,
	String system,
	@JsonProperty("tracking_id") String trackingId,
	String version,
	List<Query> queries) {

	public record Query(
		List<String> mbis,
		@JsonProperty("resource_types") List<String> resourceTypes,
		List<NewbeFilter> filters) {
	}

	public interface NewbeFilter {}

	public record Filter(
		String name,
		Object value) implements NewbeFilter {
	}

	public record TypeFilter (
		String name,
		@JsonProperty("value") TypeFilterValue value) implements NewbeFilter {

		public record TypeFilterValue(
			@JsonProperty("resource_type")
			String resourceType,
			@JsonProperty("query_parameters")
			List<QueryParameters> queryParameters) {
		}

		public record QueryParameters(String name, String value) {}

	}


}
