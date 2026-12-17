package gov.cms.ab2d.worker.processor.newbe.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import gov.cms.ab2d.worker.processor.newbe.model.Ab2dSharedExportRequest;
import gov.cms.ab2d.worker.processor.newbe.model.NewbeSharedExportRequest;
import gov.cms.ab2d.worker.processor.newbe.model.NewbeSharedExportStatus;
import lombok.extern.slf4j.Slf4j;
import lombok.val;
import org.apache.http.Header;
import org.apache.http.HttpHeaders;
import org.apache.http.HttpStatus;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.methods.RequestBuilder;
import org.apache.http.client.utils.URIBuilder;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.util.EntityUtils;

import java.net.URI;
import java.util.*;

import static gov.cms.ab2d.worker.processor.newbe.client.NewbeClientUtils.encodeBasicAuth;


@Slf4j
public class NewbeClientImpl implements NewbeClient {

	public static final String GET_TOKEN_PATH = "/auth/token";
	public static final String EXPORT_JOB_PATH = "/api/v3/$shared-export";
	public static final String JOB_STATUS_PATH = "/api/v3/jobs/%s";
	private final String baseUrl;
	private final CloseableHttpClient client;
	private final ObjectMapper mapper;

	public NewbeClientImpl(String baseUrl) {
		this.baseUrl = baseUrl;
		this.client = HttpClients.createDefault();
		this.mapper = new ObjectMapper();
		mapper.registerModule(new JavaTimeModule());
		mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
	}

	@Override
	public String getToken(String clientId, String clientSecret) throws Exception {
		val response = makeRequest(
			HttpPost.METHOD_NAME,
			GET_TOKEN_PATH,
			Map.of(
				HttpHeaders.AUTHORIZATION,"Basic " + encodeBasicAuth(clientId, clientSecret)
			),
			null
		);

		if (response.statusCode == HttpStatus.SC_OK) {
			val root = mapper.readTree(response.responseBody);
			if (root != null) {
				val accessToken = root.get("access_token");
				if (accessToken != null) {
					return accessToken.asText();
				}
			}
		}

		throw failedAssertion("Expected HTTP 200 with 'access_token' in response body", response);
	}


	@Override
	public String export(String token, Ab2dSharedExportRequest ab2dRequest) throws Exception {
		val newbeRequest = NewbeClientUtils.sharedExportRequest(ab2dRequest);
		return export(token, newbeRequest);

	}

	@Override
	public String export(String token, NewbeSharedExportRequest request) throws Exception {
		val response = makeRequest(
			HttpPost.METHOD_NAME,
			EXPORT_JOB_PATH,
			Map.of(
				HttpHeaders.AUTHORIZATION, "Bearer " + token,
				"Prefer", "respond-async",
				HttpHeaders.ACCEPT, "application/fhir+json"
			),
			mapper.writeValueAsString(request)
		);

		if (response.statusCode == HttpStatus.SC_ACCEPTED) {
			val contentLocation = response.header("content-location");
			if (contentLocation != null && !contentLocation.isEmpty()) {
				val uri = contentLocation.getFirst().getValue();
				val uriSplit = uri.split("/");
				return uriSplit[uriSplit.length - 1];
			}
		}

		throw failedAssertion("Expected HTTP 202 and 'content-location' response header", response);
	}


	@Override
	public NewbeSharedExportStatus status(String token, String jobId) throws Exception {
		val response = makeRequest(
			HttpGet.METHOD_NAME,
			JOB_STATUS_PATH.formatted(jobId),
			Map.of(
				HttpHeaders.AUTHORIZATION, "Bearer " + token,
				"Prefer", "respond-async",
				HttpHeaders.ACCEPT, "application/fhir+json"
			),
			null
		);

		if (response.statusCode == HttpStatus.SC_OK) {
			return mapper.readValue(response.responseBody, NewbeSharedExportStatus.class);
		}

		throw failedAssertion("Expected HTTP 200 for jobId " + jobId, response);

	}

	private Exception failedAssertion(String message, ResponseWrapper response) throws Exception {
		val errorMessage = "%s: %s returned %s: %s".formatted(
			message,
			response.uri,
			response.statusCode,
			response.responseBody
		);

		throw new NewbeClientException(errorMessage);
	}

	private ResponseWrapper makeRequest(
			String httpMethod,
			String path,
			Map<String,String> headers,
			String requestBody) throws Exception {
		val uri = new URIBuilder(baseUrl).setPath(path).build();
		val builder = RequestBuilder
			.create(httpMethod)
			.setUri(uri);
		if (requestBody != null) {
			builder.setEntity(new StringEntity(requestBody));
		}
		headers.forEach(builder::addHeader);
		val request = builder.build();
		try (CloseableHttpResponse response = client.execute(request)) {
			return new ResponseWrapper(uri, response);
		} catch (Exception e) {
			throw new NewbeClientException("Error executing request to " + uri, e);
		}
	}


	private static class ResponseWrapper {
		final int statusCode;
		final String responseBody;
		final URI uri;
		private final CloseableHttpResponse response;

		public ResponseWrapper(URI uri, CloseableHttpResponse response) throws Exception {
			this.statusCode = response.getStatusLine().getStatusCode();
			if (response.getEntity() != null) {
				this.responseBody = EntityUtils.toString(response.getEntity());
			} else {
				this.responseBody = "";
			}
			this.uri = uri;
			this.response = response;
		}

		public List<Header> header(String header) {
			val headers = response.getHeaders(header);
			return headers == null ? Collections.emptyList() : List.of(headers);
		}
	}
}
