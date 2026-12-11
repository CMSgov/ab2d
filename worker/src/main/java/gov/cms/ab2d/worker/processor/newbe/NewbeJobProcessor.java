package gov.cms.ab2d.worker.processor.newbe;

import gov.cms.ab2d.job.model.Job;

/**
 * Processes AB2D jobs through BCDA's NEWBE.
 * For now it only uploads the job's beneficiary list to BCDA's bucket.
 */
public interface NewbeJobProcessor {

    /** True when the {@code newbe} flag is on and a bucket is configured. */
    boolean isEnabled();

    /** Uploads the job's beneficiary list (BENE_SK, without opt-outs) to S3. The aggregated table must exist. */
    PatientIdsFile uploadBeneficiaryList(Job job);
}
