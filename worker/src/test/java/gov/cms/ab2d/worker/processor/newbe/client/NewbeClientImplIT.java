package gov.cms.ab2d.worker.processor.newbe.client;

import gov.cms.ab2d.worker.processor.newbe.model.Ab2dSharedExportRequest;
import lombok.val;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.List;

@Disabled("For testing locally in NEWBE dev")
class NewbeClientImplIT {

	// Credentials found in parameter store at /bcda/dev/sensitive/dpc_smoke_test_client_credentials
	private static final String CLIENT_ID = "TODO";
	private static final String CLIENT_SECRET = "TODO";

	@Test
	void example() throws Exception {
		val client = new NewbeClientImpl("https://dev.bcda.cms.gov");

		val exportRequest = Ab2dSharedExportRequest.builder()
			.since(OffsetDateTime.now().minusYears(1))
			.serviceDate("gt2026-02-10")
			.mbis(List.of("1S00EU7JJ00", "1S00EU7JJ11", "1S00EU7JJ18", "1S00EU8EX75", "1S00EU8EY44"))
			.build();

		val token = client.getToken(CLIENT_ID, CLIENT_SECRET);
		System.out.println("Submitting job...");
		val jobId = client.export(token, exportRequest);
		System.out.println("Job ID = " + jobId);
		System.out.println("Waiting 5 seconds for job to complete");
		Thread.sleep(5000);

		val status = client.status(token, jobId);
		System.out.println("Output files for job " + jobId + ":");
		status.output().forEach(output -> System.out.println("\t" + output.url()));
	}

}
