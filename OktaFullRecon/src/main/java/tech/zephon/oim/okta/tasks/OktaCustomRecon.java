package tech.zephon.oim.okta.tasks;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.naming.Context;
import javax.naming.InitialContext;
import javax.sql.DataSource;

import tech.zephon.oim.okta.utils.OIMSql;
import oracle.iam.connectors.icfcommon.concurrent.ThreadPoolConfig;
import oracle.iam.connectors.icfcommon.recon.AbstractReconTask;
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

public class OktaCustomRecon extends AbstractReconTask {

    private static final Log log = Log.getLog(OktaCustomRecon.class);
    private static final int DEFAULT_CORE_THREADS = 4;
    private static final int DEFAULT_MAX_THREADS = 8;
    private static final int DEFAULT_QUEUE_SIZE = 100;
    private static final long DEFAULT_KEEP_ALIVE_MS = 60000L;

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

        try {
            // 0. Preload all user->groups mappings in one streaming query so doHandle() does 0 SQL queries per user
            if (this.oimDataSource != null) {
                OIMSql sqlHelper = new OIMSql(this.oimDataSource);
                this.preloadedGroupsByUser = sqlHelper.loadAllOktaGroupsByUser();
                log.ok("Preloaded Okta groups for {0} distinct users.", this.preloadedGroupsByUser.size());
            }

            // 1. framework getting attributes based on the UI Schema
            OperationOptions ooptions = buildAttributesToGet();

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
            TargetResultHandler resultHandler = new TargetResultHandler(batchReconService);

            // 5. search
            facade.search(getObjectClass(), getFilter(), resultHandler, ooptions);

            // 6. tell OIM to process any remaining events
            batchReconService.finish();
            log.info("OktaCustomRecon processed {0} total user recon events.", resultHandler.getProcessedCount());

            // 7. update the incremental token (if configured) so the next run only pulls changes
            if (!isStopped()) {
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

        public TargetResultHandler(ReconciliationService.BatchReconciliationService batchReconService) {
            this.batchReconService = batchReconService;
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
            String oktaUid = cobject.getUid().getUidValue();
            log.ok("Handling Okta user with UID [{0}]", oktaUid);

            // 1. base OIM Recon Event from the Generic REST data
            ReconEvent reconEvent = new ReconEvent(cobject, OktaCustomRecon.this.getReconFieldMapping(),
                    OktaCustomRecon.this.getResourceConfig().getITResource(),
                    OktaCustomRecon.this.getReconciliationService().getDefaultDateFormat());

            // 2. Look up user's groups from preloaded in-memory map (O(1), 0 SQL queries per user)
            try {
                List<String> userGroups = OktaCustomRecon.this.preloadedGroupsByUser.get(oktaUid);
                List<Map<String, Object>> childTableData;
                if (userGroups != null && !userGroups.isEmpty()) {
                    childTableData = new ArrayList<>(userGroups.size());
                    for (String groupId : userGroups) {
                        Map<String, Object> childRow = new HashMap<>(2);
                        // "Group Name" must match the Target Attribute name in your Schema tab
                        childRow.put("Group Name", groupId);
                        childTableData.add(childRow);
                    }
                    log.ok("Injected {0} groups into recon event for user {1}", userGroups.size(), oktaUid);
                } else {
                    childTableData = new ArrayList<>(0);
                    log.ok("No groups found in staging table for user {0}", oktaUid);
                }
                // Always populate "Groups" (even when empty) so OIM removes stale child rows when a user has 0 groups
                reconEvent.getMultiFields().put("Groups", childTableData);
            } catch (Exception e) {
                log.error(e, "Error attaching preloaded groups for user " + oktaUid);
                throw new IllegalStateException("Failed to attach group data for Okta user " + oktaUid + ".", e);
            }

            // 3. Send the modified event to OIM
            this.batchReconService.addEvent(reconEvent);

            // 4. Track incremental recon token if Incremental Recon Attribute is configured
            String incAttrName = OktaCustomRecon.this.getIncrementalAttributeName();
            if (StringUtil.isNotBlank(incAttrName)) {
                Attribute incAttr = cobject.getAttributeByName(incAttrName);
                if (incAttr != null) {
                    Object val = AttributeUtil.getSingleValue(incAttr);
                    if (val instanceof Comparable) {
                        if (this.latestToken == null || ((Comparable) val).compareTo(this.latestToken) > 0) {
                            this.latestToken = val;
                        }
                    }
                }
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
