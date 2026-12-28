package gov.cms.ab2d.worker.processor.newbe;

import gov.cms.ab2d.job.model.Job;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** Used when {@code ab2d.newbe.enabled} is not true, so no NEWBE beans or S3 client are created. */
@Service
@ConditionalOnProperty(prefix = "ab2d.newbe", name = "enabled", havingValue = "false", matchIfMissing = true)
public class DisabledNewbeJobProcessor implements NewbeJobProcessor {

    @Override
    public boolean isEnabled() {
        return false;
    }

    @Override
    public void prepareBeneficiaryList(Job job) {
        throw disabled();
    }

    @Override
    public void submitSharedExport(Job job) {
        throw disabled();
    }

    @Override
    public void checkJobStatus(Job job) {
        throw disabled();
    }

    @Override
    public void updateJobRecords(Job job) {
        throw disabled();
    }

    private static IllegalStateException disabled() {
        return new IllegalStateException("NEWBE is disabled");
    }
}
