package tech.zephon.oim.okta.tasks;

import Thor.API.Operations.tcLookupOperationsIntf;
import Thor.API.tcResultSet;
import com.thortech.util.logging.Logger;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import oracle.iam.platform.Platform;
import oracle.iam.scheduler.api.SchedulerService;
import oracle.iam.scheduler.exception.NoJobHistoryFoundException;
import oracle.iam.scheduler.vo.JobDetails;
import oracle.iam.scheduler.vo.JobHistory;
import oracle.iam.scheduler.vo.JobParameter;
import oracle.iam.scheduler.vo.TaskSupport;

/**
 * Runs scheduled jobs in lookup-code order and resumes at the last failed job.
 */
public class MasterJobScheduledTask extends TaskSupport {

    private static final Logger LOGGER = Logger.getLogger(MasterJobScheduledTask.class.getName());
    private static final String LAST_FAILED_JOB = "Last Failed Job Name";

    private SchedulerService scheduler;
    private tcLookupOperationsIntf lookupOperations;
    private String masterJobName;
    private String lookupName;
    private String lastFailedJobName;
    private long pollIntervalSeconds;

    @Override
    @SuppressWarnings("rawtypes")
    public void execute(HashMap attributes) throws Exception {
        validate(attributes);
        scheduler = Platform.getService(SchedulerService.class);
        lookupOperations = Platform.getService(tcLookupOperationsIntf.class);
        if (scheduler == null || lookupOperations == null) {
            throw new IllegalStateException("Could not obtain OIG SchedulerService or lookup service.");
        }

        TreeMap<Integer, String> orderedJobs = loadOrderedJobs();
        int startOrder = resolveStartOrder(orderedJobs);
        String currentJob = null;
        try {
            for (Map.Entry<Integer, String> entry : orderedJobs.entrySet()) {
                if (entry.getKey() < startOrder) {
                    continue;
                }
                currentJob = entry.getValue();
                LOGGER.info("Master scheduler triggering job: " + currentJob);
                runAndWait(currentJob);
            }
            currentJob = null;
            updateMasterParameter("");
            LOGGER.info("Master scheduler completed all configured jobs.");
        } catch (Exception e) {
            if (currentJob != null) {
                try {
                    updateMasterParameter(currentJob);
                } catch (Exception updateError) {
                    e.addSuppressed(updateError);
                }
            }
            LOGGER.error("Master scheduler failed at job " + currentJob + ": " + e.getMessage(), e);
            throw e;
        }
    }

    private void validate(HashMap<?, ?> attributes) {
        lookupName = required(attributes, "Lookup Definition Name");
        masterJobName = required(attributes, "Schedule Job Name");
        String pollValue = required(attributes, "Sleep Time");
        try {
            pollIntervalSeconds = Long.parseLong(pollValue);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Sleep Time must be a positive number of seconds.", e);
        }
        if (pollIntervalSeconds < 1L) {
            throw new IllegalArgumentException("Sleep Time must be at least one second.");
        }
        Object failedValue = attributes.get(LAST_FAILED_JOB);
        lastFailedJobName = failedValue == null ? null : failedValue.toString().trim();
        if (lastFailedJobName != null && lastFailedJobName.isEmpty()) {
            lastFailedJobName = null;
        }
    }

    private String required(Map<?, ?> attributes, String name) {
        Object value = attributes.get(name);
        if (value == null || value.toString().trim().isEmpty()) {
            throw new IllegalArgumentException("Required parameter '" + name + "' is missing.");
        }
        return value.toString().trim();
    }

    private TreeMap<Integer, String> loadOrderedJobs() throws Exception {
        tcResultSet result = lookupOperations.getLookupValues(lookupName);
        if (result == null || result.getRowCount() == 0) {
            throw new IllegalStateException("Lookup definition has no job sequence entries: " + lookupName);
        }

        TreeMap<Integer, String> jobs = new TreeMap<>();
        for (int row = 0; row < result.getTotalRowCount(); row++) {
            result.goToRow(row);
            String code = result.getStringValue("Lookup Definition.Lookup Code Information.Code Key");
            String jobName = result.getStringValue("Lookup Definition.Lookup Code Information.Decode");
            int order;
            try {
                order = Integer.parseInt(code);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Lookup code must be an integer sequence: " + code, e);
            }
            if (order < 1 || jobName == null || jobName.trim().isEmpty()) {
                throw new IllegalArgumentException("Lookup sequence entries require a positive code and job name.");
            }
            if (jobs.put(order, jobName.trim()) != null) {
                throw new IllegalArgumentException("Duplicate job sequence number in lookup: " + order);
            }
        }
        if (jobs.isEmpty()) {
            throw new IllegalStateException("Lookup definition contains no executable jobs: " + lookupName);
        }
        return jobs;
    }

    private int resolveStartOrder(TreeMap<Integer, String> jobs) {
        if (lastFailedJobName == null) {
            return jobs.firstKey();
        }
        for (Map.Entry<Integer, String> entry : jobs.entrySet()) {
            if (lastFailedJobName.equals(entry.getValue())) {
                LOGGER.info("Resuming master sequence at previously failed job: " + lastFailedJobName);
                return entry.getKey();
            }
        }
        throw new IllegalArgumentException("Last Failed Job Name is not present in lookup " + lookupName
                + ": " + lastFailedJobName);
    }

    private void runAndWait(String jobName) throws Exception {
        JobHistory priorHistory = getLastHistory(jobName, true);
        scheduler.triggerNow(jobName);

        while (!isStop()) {
            TimeUnit.SECONDS.sleep(pollIntervalSeconds);
            JobHistory currentHistory = getLastHistory(jobName, false);
            if (currentHistory == null) {
                continue;
            }
            if (priorHistory != null && priorHistory.getId() != null
                    && priorHistory.getId().equals(currentHistory.getId())) {
                // The triggered execution has not yet written a new history row.
                continue;
            }

            String status = currentHistory.getStatus();
            LOGGER.info("Job " + jobName + " history " + currentHistory.getId() + " status=" + status);
            if ("1".equals(status) || "5".equals(status)) {
                continue;
            }
            // OIG scheduler history status 2 is the completed state used by the legacy master job.
            if ("2".equals(status)) {
                return;
            }
            throw new IllegalStateException("Scheduled job " + jobName + " ended with status " + status);
        }
        throw new IllegalStateException("Master scheduler stop requested while waiting for " + jobName);
    }

    private JobHistory getLastHistory(String jobName, boolean allowMissing) throws Exception {
        try {
            return scheduler.getLastHistoryOfJob(jobName);
        } catch (NoJobHistoryFoundException e) {
            if (allowMissing) {
                return null;
            }
            return null;
        }
    }

    private void updateMasterParameter(String value) throws Exception {
        JobDetails details = scheduler.getJobDetail(masterJobName);
        if (details == null || details.getAttributes() == null) {
            throw new IllegalStateException("Could not find master job details/parameters: " + masterJobName);
        }
        JobParameter parameter = details.getAttributes().get(LAST_FAILED_JOB);
        if (parameter == null) {
            throw new IllegalStateException("Master job is missing parameter: " + LAST_FAILED_JOB);
        }
        parameter.setValue(value == null ? "" : value);
        scheduler.updateJob(details);
    }

    @Override
    public HashMap getAttributes() {
        return null;
    }

    @Override
    public void setAttributes() {
    }
}
