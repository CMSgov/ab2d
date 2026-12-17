package gov.cms.ab2d.worker.processor.newbe.model;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/*
	This represents the status response from <newbe-base-url>/api/v3/jobs/<job-id>
	Example:

	{
	  "transactionTime": "2026-12-16T10:05:00Z",
	  "request": "https://dev.bcda.cms.gov/api/v3/$shared-export",
	  "requiresAccessToken": true,
	  "output": [
	    {
	      "type": "ExplanationOfBenefit",
	      "url": "135552/9d8be87d-c238-42de-baf2-a49cac30aa2b.ndjson"
	    }
	  ],
	  "error": [],
	  "JobID": 135552
	}
 */
public record NewbeSharedExportStatus(
	String transactionTime,
	String request,
	Boolean requiresAccessToken,
	List<Output> output,
	List<Object> error,
	@JsonProperty("JobID") Integer jobID) {

	public record Output(String type, String url) {}


}
