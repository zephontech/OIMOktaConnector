package tech.zephon.oim.okta.tasks;

import com.thortech.util.logging.Logger;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.naming.Context;
import javax.naming.InitialContext;
import javax.sql.DataSource;

import tech.zephon.oim.okta.utils.ClientHandler;
import tech.zephon.oim.okta.utils.OktaGroupSnapshots;
import tech.zephon.oim.okta.utils.OktaUserOperations;
import oracle.iam.platform.Platform;
import oracle.iam.provisioning.api.ApplicationInstanceService;

/**
 * Scheduled task to populate OKTA_USER_GROUPS staging table
 */
public class InsertOktaGroups extends OktaRestTask {
    private Logger logger = Logger.getLogger(InsertOktaGroups.class.getName());
    
    private String applicationName;
    private boolean allowEmptyGroups;
    private DataSource oimDataSource;
    private Map<String, Object> authParams = new HashMap();

    @Override
    protected void execute() {
        logger.info("========== InsertOktaGroups Task Starting: " + new Date() + " ==========");
        
        // validate ui parameters and get db connection
        try {
            this.validate(getAttributeMap());
        } catch (Exception e) {
            logger.error("Initialization error: " + e.getMessage());
            throw new RuntimeException(e);
        }

        long itResourceKey = 0;

        // get okta api credentials from OIM application instance
        try {
            itResourceKey = Platform.getService(ApplicationInstanceService.class)
                    .findApplicationInstanceByName(this.applicationName).getItResourceKey();
            this.authParams = ClientHandler.createAuthParams(getITResource(itResourceKey));
            logger.info("Dynamically retrieved IT Resource Key: " + itResourceKey);
            
        } catch (Exception e) {
            logger.error("ERROR getting OIM Application credentials or IT Resource Key", e);
            throw new RuntimeException(e);
        }

        if (this.authParams == null || this.authParams.isEmpty()) {
            throw new RuntimeException("ERROR: Authentication parameters are empty.");
        }

        if (itResourceKey == 0) {
            throw new RuntimeException("ERROR: IT Resource Key could not be determined.");
        }

        // process info
        OktaUserOperations oktaOps = new OktaUserOperations(this.authParams);
        OktaGroupSnapshots snapshots = new OktaGroupSnapshots(this.oimDataSource);
        long startMs = System.currentTimeMillis();

        try (OktaGroupSnapshots.LockedSnapshot snapshot = snapshots.lock(itResourceKey)) {
            logger.info("Fetching groups from Okta...");
            List<Map> groups = oktaOps.getAllGroups();
            if (groups == null || groups.isEmpty()) {
                if (!this.allowEmptyGroups) {
                    throw new IllegalStateException("Okta returned no groups. Existing staging data was retained. "
                            + "Set 'Allow Empty Groups' to true only when an empty group snapshot is intentional.");
                }
                logger.warn("Okta returned no groups and Allow Empty Groups is true; publishing an empty snapshot.");
            }
            if (groups == null || groups.isEmpty()) {
                groups = java.util.Collections.emptyList();
            }

            try (OktaGroupSnapshots.Draft draft = snapshot.beginDraft()) {
                logger.info("Loading snapshot " + draft.id() + " for " + groups.size() + " groups...");
                int groupIndex = 0;
                for (Map group : groups) {
                    checkStop();
                    String groupId = (String) group.get("id");
                    if (groupId == null || groupId.isEmpty()) {
                        throw new IllegalStateException("Okta returned a group without its ID");
                    }
                    oktaOps.streamGroupMemberIds(groupId, itResourceKey + "~" + groupId, draft);
                    groupIndex++;
                    if (groupIndex % 50 == 0) {
                        logger.info("Progress: processed " + groupIndex + "/" + groups.size()
                                + " groups (" + draft.rowCount() + " memberships loaded)...");
                    }
                }
                checkStop();
                int changedUsers = snapshot.publish(draft);
                long elapsedSec = (System.currentTimeMillis() - startMs) / 1000L;
                logger.info("Published Okta group snapshot " + draft.id() + " with " + draft.rowCount()
                        + " memberships and queued " + changedUsers + " changed users in " + elapsedSec + "s.");
            }
        } catch (Exception e) {
            logger.error("ERROR during Okta API or Database operations", e);
            throw new RuntimeException(e);
        } finally {
            oktaOps.closeSharedHttpClient();
        }
        
        logger.info("========== InsertOktaGroups Task Ending ==========");
    }

    private void checkStop() {
        if (isStop() || isStopped()) {
            throw new IllegalStateException("InsertOktaGroups was stopped. The published snapshot was retained.");
        }
    }

    private void validate(Map<?, ?> hm) throws Exception {
        this.applicationName = (String) hm.get("Application Name");
        if (this.applicationName == null || this.applicationName.isEmpty()) {
            throw new Exception("Required parameter 'Application Name' is missing.");
        }

        Object allowEmptyValue = hm.get("Allow Empty Groups");
        if (allowEmptyValue != null && !allowEmptyValue.toString().trim().isEmpty()) {
            String normalized = allowEmptyValue.toString().trim();
            if (!"true".equalsIgnoreCase(normalized) && !"false".equalsIgnoreCase(normalized)) {
                throw new Exception("Parameter 'Allow Empty Groups' must be true or false.");
            }
            this.allowEmptyGroups = Boolean.parseBoolean(normalized);
        } else {
            this.allowEmptyGroups = false;
        }
        
        // hardcode the database JNDI Name for test maybe make param and update task.xml
        String dataSourceName = "jdbc/ApplicationDBDS"; 
        
        try {
            Context context = new InitialContext();
            this.oimDataSource = (DataSource) context.lookup(dataSourceName);
            logger.info("Successfully connected to database: " + dataSourceName);
        } catch (Exception e) {
            throw new Exception("Failed to get OIM Datasource: " + dataSourceName, e);
        }
    }

    @Override
    public HashMap getAttributes() {
        return null;
    }

    @Override
    public void setAttributes() {
    }
}
