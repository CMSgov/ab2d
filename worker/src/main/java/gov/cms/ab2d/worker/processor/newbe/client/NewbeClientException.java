package gov.cms.ab2d.worker.processor.newbe.client;

public class NewbeClientException extends RuntimeException {

	public NewbeClientException(String message) {
		super(message);
	}

	public NewbeClientException(String message, Throwable cause) {
		super(message, cause);
	}
}
