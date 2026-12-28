package gov.cms.ab2d.worker.processor.newbe;

import gov.cms.ab2d.job.model.Job;

/**
 * Processes AB2D jobs through BCDA's NEWBE. The steps run in this order, after the job's aggregated table is built:
 */
public interface NewbeJobProcessor {

    /** True when the {@code newbe} flag is on and a bucket is configured. */
    boolean isEnabled();

    /** Uploads the job's beneficiary list (BENE_SK, without opt-outs) to S3. The aggregated table must exist. */
    void prepareBeneficiaryList(Job job);

    /** Will submit the job to NEWBE's $shared-export and keep the returned NEWBE job ID. Placeholder. */
    void submitSharedExport(Job job);

    /** Will check the NEWBE job's status until it is complete. Placeholder. */
    void checkJobStatus(Job job);

    /** Will update the AB2D job and its outputs from the NEWBE status. Placeholder. */
    void updateJobRecords(Job job);
}
