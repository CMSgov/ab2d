package gov.cms.ab2d.worker.processor.newbe.client;

import gov.cms.ab2d.worker.processor.newbe.model.Ab2dSharedExportRequest;
import gov.cms.ab2d.worker.processor.newbe.model.NewbeSharedExportRequest;
import gov.cms.ab2d.worker.processor.newbe.model.NewbeSharedExportStatus;

public interface NewbeClient {

	// Retrieve token via basic auth using client ID and secret
	String getToken(String clientId, String clientSecret) throws Exception;

	// Submit a shared-export job and return job ID
	String export(String token, NewbeSharedExportRequest request) throws Exception;

	// Convert Ab2dSharedExportRequest to NewbeSharedExportRequest and submit a shared-export job
	String export(String token, Ab2dSharedExportRequest request)  throws Exception;

	// Get status for NEWBE job
	NewbeSharedExportStatus status(String token, String jobId) throws Exception;
}
