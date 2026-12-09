package tech.zephon.oim.okta.tasks;

import com.thortech.util.logging.Logger;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.naming.Context;
import javax.naming.InitialContext;
import javax.sql.DataSource;

import tech.zephon.oim.api.OIMITResources;

import tech.zephon.oim.okta.utils.ClientHandler;
import tech.zephon.oim.okta.utils.OIMSql;
import tech.zephon.oim.okta.utils.OktaUserOperations;
import oracle.iam.application.api.ApplicationManager;
import oracle.iam.application.vo.Application;
import oracle.iam.application.vo.Attribute;
import oracle.iam.application.vo.BasicAttribute;
import oracle.iam.platform.Platform;
import oracle.iam.scheduler.vo.TaskSupport;

/**
 * Scheduled task to populate OKTA_USER_GROUPS staging table
 */
public class InsertOktaGroups extends TaskSupport {
    private Logger logger = Logger.getLogger(InsertOktaGroups.class.getName());
    
    private String applicationName;
    private boolean allowEmptyGroups;
    private DataSource oimDataSource;
    private Map<String, Object> authParams = new HashMap();

    @Override
    public void execute(HashMap hm) throws Exception {
        logger.info("========== InsertOktaGroups Task Starting: " + new Date() + " ==========");
        
        // validate ui parameters and get db connection
        try {
            this.validate(hm);
        } catch (Exception e) {
            logger.error("Initialization error: " + e.getMessage());
            throw new RuntimeException(e);
        }

        long itResourceKey = 0;

        // get okta api credentials from OIM application instance
        try {
            ApplicationManager ams = Platform.getService(ApplicationManager.class);
            Application app = ams.getApplication(this.applicationName);
            List<Attribute> advattrs = app.getAdvanceConfig();
            List<BasicAttribute> battrs = app.getBasicConfig();
            this.authParams = ClientHandler.createAuthParams(advattrs, battrs);
            
            // get it resource key
            OIMITResources itResHelper = new OIMITResources();
            itResourceKey = itResHelper.getItResource(this.applicationName);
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
        OIMSql sqlHelper = new OIMSql(this.oimDataSource);
        long startMs = System.currentTimeMillis();

        try {
            // Fetch and validate the complete group listing before replacing the current snapshot.
            logger.info("Step 1: Fetching groups from Okta...");
            List<Map> groups = oktaOps.getAllGroups();
            if (groups == null || groups.isEmpty()) {
                if (!this.allowEmptyGroups) {
                    throw new IllegalStateException("Okta returned no groups. Existing staging data was retained. "
                            + "Set 'Allow Empty Groups' to true only when an empty group snapshot is intentional.");
                }
                logger.warn("Okta returned no groups and Allow Empty Groups is true; replacing the staging snapshot with an empty set.");
            }

            // Only truncate after the full group listing has been fetched and validated.
            logger.info("Step 2: Truncating OKTA_USER_GROUPS table...");
            sqlHelper.truncateOktaGroups();

            if (groups == null || groups.isEmpty()) {
                logger.info("Staging table is now intentionally empty; no group memberships to insert.");
                return;
            }

            logger.info("Found " + groups.size() + " groups. Streaming members with JDBC batching (batchSize=5000)...");

            long insertCount = 0L;
            boolean stopRequested = false;
            try (OIMSql.BatchGroupInserter batchInserter = sqlHelper.createBatchGroupInserter(5000, 50000)) {
                int groupIndex = 0;
                for (Map group : groups) {
                    if (this.isStop()) {
                        logger.warn("Stop requested during InsertOktaGroups at group " + groupIndex + " of " + groups.size());
                        stopRequested = true;
                        break;
                    }
                    groupIndex++;
                    String groupId = (String) group.get("id");
                    if (groupId == null || groupId.isEmpty()) {
                        continue;
                    }

                    // prepend combine IT Resource Key and raw GUID (e.g., "127~00geq...")
                    String prefixedGroupId = itResourceKey + "~" + groupId;

                    // stream users for specific group directly into JDBC batch
                    oktaOps.streamGroupMemberIds(groupId, prefixedGroupId, batchInserter);
                    insertCount = batchInserter.getTotalInserted();

                    if (groupIndex % 50 == 0) {
                        logger.info("Progress: processed " + groupIndex + "/" + groups.size()
                                + " groups (" + insertCount + " memberships queued)...");
                    }
                }
                batchInserter.flushAndCommit();
                insertCount = batchInserter.getTotalInserted();
            }

            if (stopRequested) {
                throw new IllegalStateException("InsertOktaGroups was stopped before all groups were processed. "
                        + "The staging table is incomplete; rerun this task before account reconciliation.");
            }

            long elapsedSec = (System.currentTimeMillis() - startMs) / 1000L;
            logger.info("Step 3: Complete. Successfully inserted " + insertCount
                    + " membership records in " + elapsedSec + "s.");
        } catch (Exception e) {
            logger.error("ERROR during Okta API or Database operations", e);
            throw new RuntimeException(e);
        } finally {
            oktaOps.closeSharedHttpClient();
        }
        
        logger.info("========== InsertOktaGroups Task Ending ==========");
    }

    private void validate(HashMap hm) throws Exception {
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
