package gov.cms.ab2d.worker.processor.newbe.client;

import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;

import gov.cms.ab2d.worker.processor.newbe.model.Ab2dSharedExportRequest;
import lombok.val;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static gov.cms.ab2d.worker.processor.newbe.client.NewbeClientImpl.*;
import static gov.cms.ab2d.worker.processor.newbe.client.NewbeClientUtils.encodeBasicAuth;
import static org.apache.http.HttpHeaders.AUTHORIZATION;
import static org.junit.jupiter.api.Assertions.*;

@WireMockTest
class NewbeClientImplTest {

	@Test
	void testGetToken(WireMockRuntimeInfo wm) throws Exception {
		val mockResponse =
		"""
		{
		  "access_token": "xyz",
		  "expires_in": "1200",
		  "token_type": "bearer"
		}
		""";
		wm.getWireMock().register(
			post(GET_TOKEN_PATH)
			.willReturn(ok(mockResponse))
		);

		val clientId = "abc";
		val clientSecret = "pass123";
		val client = new NewbeClientImpl(wm.getHttpBaseUrl());
		val token = client.getToken(clientId, clientSecret);

		assertEquals("xyz", token);

		verify(postRequestedFor(
			urlEqualTo(GET_TOKEN_PATH))
			.withHeader(AUTHORIZATION, equalTo("Basic " + encodeBasicAuth(clientId, clientSecret)))
		);
	}

	@Test
	void testExportJob(WireMockRuntimeInfo wm) throws Exception {
		wm.getWireMock().register(
			post(EXPORT_JOB_PATH)
			.willReturn(
				status(202)
				.withHeader("content-location", "https://test.xyz/api/v3/jobs/12345")
			)
		);

		val client = new NewbeClientImpl(wm.getHttpBaseUrl());
		val exportRequest = Ab2dSharedExportRequest.builder()
			.trackingId("999")
			.since(OffsetDateTime.parse("2026-02-10T12:00:00-05:00"))
			.serviceDate("gt2026-02-10")
			.mbis(List.of("1S00EU7JJ00", "1S00EU7JJ11", "1S00EU7JJ18", "1S00EU8EX75", "1S00EU8EY44"))
			.build();

		val jobId = client.export("xyz", exportRequest);
		assertEquals("12345", jobId);

		val expectedRequest =
		"""
		{
		  "source_query": "https://dev.ab2d.cms.gov/api/v3/fhir/Patient/$export?_type=ExplanationOfBenefit&newbe-test=true",
		  "system": "AB2D",
		  "tracking_id": "999",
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
				  "value": "2026-02-10T12:00:00-05:00"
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
		""";

		verify(postRequestedFor(
			urlEqualTo(EXPORT_JOB_PATH))
			.withHeader(AUTHORIZATION, equalTo("Bearer xyz"))
			.withRequestBody(equalToJson(expectedRequest, true, true))

		);
	}

	@Test
	void testJobStatus(WireMockRuntimeInfo wm) throws Exception {
		val mockJobId = "135001";
		val mockResponse =
		"""
		{
		  "transactionTime": "2026-12-16T10:05:00Z",
		  "request": "https://test.xyz/api/v3/$shared-export",
		  "requiresAccessToken": true,
		  "output": [
		    {
		      "type": "ExplanationOfBenefit",
		      "url": "135001/9d8be87d-c238-42de-baf2-a49cac30aa2b.ndjson"
		    }
		  ],
		  "error": [],
		  "JobID": 135001
		}
		""";

		wm.getWireMock().register(
			get(JOB_STATUS_PATH.formatted(mockJobId))
			.willReturn(ok(mockResponse))
		);

		val client = new NewbeClientImpl(wm.getHttpBaseUrl());
		val response = client.status("xyz", mockJobId);
		assertEquals(mockJobId, String.valueOf(response.jobID()));
		assertEquals("135001/9d8be87d-c238-42de-baf2-a49cac30aa2b.ndjson", response.output().getFirst().url());

		verify(getRequestedFor(
			urlEqualTo(JOB_STATUS_PATH.formatted(mockJobId)))
			.withHeader(AUTHORIZATION, equalTo("Bearer xyz"))
		);
	}

}
