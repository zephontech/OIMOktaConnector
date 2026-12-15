package tech.zephon.oim.okta.tasks;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import javax.naming.Context;
import javax.naming.InitialContext;
import javax.sql.DataSource;

import tech.zephon.oim.okta.utils.OIMSql;
import tech.zephon.oim.okta.utils.OktaGroupSnapshots;
import oracle.iam.connectors.icfcommon.Lookup;
import oracle.iam.connectors.icfcommon.concurrent.ThreadPoolConfig;
import oracle.iam.connectors.icfcommon.recon.ReconEvent;
import oracle.iam.connectors.icfcommon.service.ReconciliationService;
import org.identityconnectors.common.StringUtil;
import org.identityconnectors.common.logging.Log;
import org.identityconnectors.framework.api.ConnectorFacade;
import org.identityconnectors.framework.common.objects.Attribute;
import org.identityconnectors.framework.common.objects.AttributeUtil;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.OperationOptions;
import org.identityconnectors.framework.common.objects.ResultsHandler;
import org.identityconnectors.framework.common.objects.filter.AndFilter;
import org.identityconnectors.framework.common.objects.filter.Filter;
import org.identityconnectors.framework.common.objects.filter.GreaterThanFilter;

public class OktaCustomRecon extends OktaAccountReconTask {

    private static final Log log = Log.getLog(OktaCustomRecon.class);
    private static final int DEFAULT_CORE_THREADS = 4;
    private static final int DEFAULT_MAX_THREADS = 8;
    private static final int DEFAULT_QUEUE_SIZE = 100;
    private static final long DEFAULT_KEEP_ALIVE_MS = 60000L;
    private static final String LAST_UPDATED = "lastUpdated";

    private DataSource oimDataSource;
    private Map<String, List<String>> preloadedGroupsByUser = Collections.emptyMap();

    @Override
    public void init() {

        super.init();

        // connect to the oim db
        try {
            Context context = new InitialContext();
            // hardcoding the JNDI name for now, just like the other task
            this.oimDataSource = (DataSource) context.lookup("jdbc/ApplicationDBDS");
            log.info("OktaCustomRecon successfully connected to database.");
        } catch (Exception e) {
            log.error(e, "Failed to get OIM Datasource");
            throw new IllegalStateException("OktaCustomRecon cannot continue without jdbc/ApplicationDBDS.", e);
        }
    }

    @Override
    protected void execute() {
        long itResourceKey = Long.parseLong(getITResourceKey());
        OktaGroupSnapshots snapshots = new OktaGroupSnapshots(oimDataSource);
        try (OktaGroupSnapshots.LockedSnapshot snapshot = snapshots.lock(itResourceKey)) {
            snapshot.publishedId();
            Lookup reconFields = getReconFieldMapping();
            GroupMapping groupMapping = resolveGroupMapping(getAccountSchema(getApplication()), reconFields);
            log.info("Okta group reconciliation field: {0}", groupMapping);

            // 0. Preload all user->groups mappings in one streaming query so doHandle() does 0 SQL queries per user
            if (this.oimDataSource != null) {
                OIMSql sqlHelper = new OIMSql(this.oimDataSource);
                this.preloadedGroupsByUser = sqlHelper.loadAllOktaGroupsByUser(itResourceKey);
                log.ok("Preloaded Okta groups for {0} distinct users.", this.preloadedGroupsByUser.size());
            }

            // 1. framework getting attributes based on the UI Schema (excluding groups, which come from staging)
            String incrementalAttribute = getIncrementalAttributeName();
            Filter searchFilter = getFilter();
            Long lastUpdatedCutoff = null;
            if (LAST_UPDATED.equalsIgnoreCase(incrementalAttribute)
                    && StringUtil.isNotBlank(getParameter(TPAR_LATEST_TOKEN))) {
                // OIG appends the watermark as the right-hand side of the configured filter.
                // Extract the cutoff so OktaConnector pushes lastUpdated gt "..." server-side
                // and TargetResultHandler enforces exact timestamp comparison for all connectors.
                if (searchFilter instanceof AndFilter) {
                    AndFilter combined = (AndFilter) searchFilter;
                    lastUpdatedCutoff = readLastUpdatedCutoff(combined.getRight());
                    searchFilter = combined.getLeft();
                } else {
                    lastUpdatedCutoff = readLastUpdatedCutoff(searchFilter);
                    searchFilter = null;
                }
            }
            OperationOptions ooptions = buildAccountAttributesToGet(lastUpdatedCutoff);

            // 2. get connector
            ConnectorFacade facade = getConnectorFacade();

            // 3. set up the OIM batch processing engine with multi-threaded ThreadPoolConfig
            int reconBatchSize = getResourceConfig().getReconBatchSize();
            boolean ignoreEventDisabled = getResourceConfig().isIgnoreEventDisabled();
            ThreadPoolConfig threadPoolConfig = resolveReconThreadPoolConfig();
            int timeoutHours = getResourceConfig().getProcessReconEventTimeOut();

            log.info("OktaCustomRecon starting BatchReconciliationService: batchSize={0}, ignoreEventDisabled={1}, threadPool={2}, timeoutHours={3}",
                    reconBatchSize, ignoreEventDisabled, threadPoolConfig, timeoutHours);

            ReconciliationService.BatchReconciliationService batchReconService = getReconciliationService().createBatchReconciliationService(
                    getResourceObjectName(), reconBatchSize,
                    ignoreEventDisabled, threadPoolConfig,
                    timeoutHours);

            // 4. Create our custom interceptor (the inner class at the bottom)
            TargetResultHandler resultHandler = new TargetResultHandler(batchReconService, reconFields, groupMapping,
                    incrementalAttribute, lastUpdatedCutoff);

            // 5. search
            facade.search(getObjectClass(), searchFilter, resultHandler, ooptions);

            // 6. tell OIM to process any remaining events
            batchReconService.finish();
            log.info("OktaCustomRecon processed {0} total user recon events.", resultHandler.getProcessedCount());

            // 7. update the incremental token (if configured) so the next run only pulls changes
            if (!isStopped() && resultHandler.getLatestToken() != null) {
                updateTokenParameter(resultHandler.getLatestToken());
                log.ok("Incremental token updated.");
            }

        } catch (Exception e) {
            log.error(e, "FATAL ERROR in OktaCustomRecon execute() method.");
            throw new IllegalStateException("OktaCustomRecon failed; reconciliation must not be treated as successful.", e);
        } finally {
            this.preloadedGroupsByUser = Collections.emptyMap();
        }

        log.ok("OktaCustomRecon execute() Ending");
    }

    static long readLastUpdatedCutoff(Filter tokenFilter) {
        if (tokenFilter instanceof GreaterThanFilter) {
            Attribute attribute = ((GreaterThanFilter) tokenFilter).getAttribute();
            if (LAST_UPDATED.equalsIgnoreCase(attribute.getName())) {
                return lastUpdatedMillis(AttributeUtil.getSingleValue(attribute));
            }
        }
        throw new IllegalStateException("OIG did not build the expected lastUpdated token filter");
    }

    static long lastUpdatedMillis(Object value) {
        if (value instanceof Long) {
            return (Long) value;
        }
        if (value instanceof String) {
            try {
                return OffsetDateTime.parse((String) value).toInstant().toEpochMilli();
            } catch (DateTimeParseException e) {
                throw new IllegalStateException("Okta lastUpdated is not a valid ISO-8601 timestamp", e);
            }
        }
        throw new IllegalStateException("Okta lastUpdated is missing or has an unsupported value type");
    }

    /**
     * Resolves the reconciliation ThreadPoolConfig, guarding against the NPE bug in
     * icf-oim-intg's ResourceConfig.getReconThreadPoolConfig() and upgrading the
     * single-threaded default (1 core / 1 max) to a multi-threaded pool (4 core / 8 max).
     */
    private ThreadPoolConfig resolveReconThreadPoolConfig() {
        ThreadPoolConfig configured = null;
        try {
            configured = getResourceConfig().getReconThreadPoolConfig();
        } catch (Exception e) {
            log.warn(e, "ResourceConfig.getReconThreadPoolConfig() threw an exception; falling back to default multi-threaded config.");
        }
        if (configured != null && configured.getMaximumPoolSize() > 1) {
            return configured;
        }
        return new ThreadPoolConfig.Builder()
                .setCorePoolSize(DEFAULT_CORE_THREADS)
                .setMaximumPoolSize(DEFAULT_MAX_THREADS)
                .setQueueSize(DEFAULT_QUEUE_SIZE)
                .setKeepAliveTime(DEFAULT_KEEP_ALIVE_MS)
                .build();
    }

    // inner class
    private class TargetResultHandler implements ResultsHandler {

        private Object latestToken;
        private long processedCount = 0L;
        private final ReconciliationService.BatchReconciliationService batchReconService;
        private final Lookup reconFields;
        private final GroupMapping groupMapping;
        private final String incrementalAttribute;
        private final Long lastUpdatedCutoff;

        TargetResultHandler(ReconciliationService.BatchReconciliationService batchReconService,
                Lookup reconFields, GroupMapping groupMapping, String incrementalAttribute, Long lastUpdatedCutoff) {
            this.batchReconService = batchReconService;
            this.reconFields = reconFields;
            this.groupMapping = groupMapping;
            this.incrementalAttribute = incrementalAttribute;
            this.lastUpdatedCutoff = lastUpdatedCutoff;
        }

        @Override
        public boolean handle(ConnectorObject obj) {
            try {
                doHandle(obj);
            } catch (Exception e) {
                log.error(e, "Failed to process Okta reconciliation event; failing the scheduled task.");
                throw new IllegalStateException("Failed to process an Okta reconciliation event.", e);
            }
            return !OktaCustomRecon.this.isStopped();
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        private void doHandle(ConnectorObject cobject) {
            Object tokenValue = null;
            if (StringUtil.isNotBlank(incrementalAttribute)) {
                Attribute attribute = cobject.getAttributeByName(incrementalAttribute);
                tokenValue = attribute == null ? null : AttributeUtil.getSingleValue(attribute);
                if (LAST_UPDATED.equalsIgnoreCase(incrementalAttribute)) {
                    long lastUpdated = lastUpdatedMillis(tokenValue);
                    if (lastUpdatedCutoff != null && lastUpdated <= lastUpdatedCutoff) {
                        return;
                    }
                    tokenValue = lastUpdated;
                }
            }

            String oktaUid = cobject.getUid().getUidValue();
            log.ok("Handling Okta user with UID [{0}]", oktaUid);

            List<String> userGroups = preloadedGroupsByUser.getOrDefault(oktaUid, Collections.emptyList());
            ReconEvent reconEvent = buildEvent(cobject, reconFields, groupMapping, userGroups);
            this.batchReconService.addEvent(reconEvent);

            if (tokenValue instanceof Comparable
                    && (this.latestToken == null || ((Comparable) tokenValue).compareTo(this.latestToken) > 0)) {
                this.latestToken = tokenValue;
            }

            this.processedCount++;
            if (this.processedCount % 5000L == 0L) {
                log.info("OktaCustomRecon progress: queued {0} user recon events...", this.processedCount);
            }
        }

        public long getProcessedCount() {
            return this.processedCount;
        }

        public Object getLatestToken() {
            return this.latestToken;
        }
    }

}
