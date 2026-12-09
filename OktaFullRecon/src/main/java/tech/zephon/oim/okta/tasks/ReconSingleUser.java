/*
 * To change this license header, choose License Headers in Project Properties.
 * To change this template file, choose Tools | Templates
 * and open the template in the editor.
 */
package tech.zephon.oim.okta.tasks;

import com.thortech.util.logging.Logger;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import tech.zephon.oim.api.OIMITResources;

import tech.zephon.oim.okta.utils.ClientHandler;
import tech.zephon.oim.okta.utils.OktaUserOperations;
import oracle.iam.application.api.ApplicationManager;
import oracle.iam.application.vo.Application;
import oracle.iam.application.vo.Attribute;
import oracle.iam.application.vo.BasicAttribute;
import oracle.iam.identity.exception.NoSuchUserException;
import oracle.iam.identity.usermgmt.api.UserManager;
import oracle.iam.identity.usermgmt.vo.User;
import oracle.iam.platform.Platform;
import oracle.iam.reconciliation.api.BatchAttributes;
import oracle.iam.reconciliation.api.ChangeType;
import oracle.iam.reconciliation.api.InputData;
import oracle.iam.reconciliation.api.ReconOperationsService;
import oracle.iam.reconciliation.api.ReconciliationResult;
import oracle.iam.scheduler.vo.TaskSupport;

/**
 *
 * @author Frederick.Forester
 */
public class ReconSingleUser extends TaskSupport {
    private String applicationName;
    private String itResourceName = "Okta";
    private ReconOperationsService oimReconOp;
    private UserManager oimUserOp;
    private Map<String, Object> authParams = new HashMap();
    private String userId;
    private Logger logger = Logger.getLogger(ReconSingleUser.class.getName());

    @Override
    public void execute(HashMap hm) throws Exception {
        logger.info("========== ReconSingleUser Task Starting: " + new Date() + " ==========");
        
        List<Attribute> advattrs = null;
        List<BasicAttribute> battrs = null;

        try {
            this.validate(hm);
        } catch (Exception e) {
            logger.error("Invalid parameters:" + e.getMessage(), e);
            throw new RuntimeException(e);
        }

        long itResourceKey = 0;
        try {
            ApplicationManager ams = Platform.getService(ApplicationManager.class);
            Application app = ams.getApplication(this.applicationName);
            advattrs = app.getAdvanceConfig();
            battrs = app.getBasicConfig();
            this.authParams = ClientHandler.createAuthParams(advattrs, battrs);
            oimReconOp = Platform.getService(ReconOperationsService.class);
            
            OIMITResources itResHelper = new OIMITResources();
            itResourceKey = itResHelper.getItResource(this.applicationName);
            logger.info("Retrieved IT Resource Key: " + itResourceKey);
            
        } catch (Exception e) {
            logger.error("ERROR during initialization or getting IT Resource Key.", e);
            throw new RuntimeException(e);
        }

        if (this.authParams == null || this.authParams.isEmpty() || itResourceKey == 0) {
            throw new RuntimeException("ERROR: Auth parameters or IT Resource Key are invalid.");
        }
        
        OktaUserOperations userOps = new OktaUserOperations(this.authParams);
        try {
            logger.info("Attempting to find Okta user with login: " + this.userId);
            Map user = userOps.getUserByLogin(this.userId);
            
            if (user == null || user.isEmpty()) {
                logger.error("FAILED to find user in Okta with login: " + this.userId + ". Stopping task.");
                throw new RuntimeException("Invalid Okta User: " + this.userId);
            }
            
            String guid = (String) user.get("id");
            logger.info("User found. GUID: " + guid + ". Fetching groups...");
            
            List<Map> oktaRoles = userOps.getGroupsForUser(guid);
            
            reconUser(user, oktaRoles, itResourceKey);

        } catch (Exception e) {
            logger.error("FATAL ERROR in execute method after fetching user.", e);
            throw new RuntimeException(e);
        }
        logger.info("========== ReconSingleUser Task Ending Successfully: " + new Date() + " ==========");
    }

    public void reconUser(Map oktaData, List<Map> groups, long itResourceKey) throws Exception {
        HashMap<String, Serializable> reconData = new HashMap<>();

        // Get attributes directly from the map. Now safe because OktaParser guarantees non-null values.
        reconData.put("Email", (String)oktaData.get("email"));
        reconData.put("First Name", (String)oktaData.get("firstName"));
        reconData.put("Last Name", (String)oktaData.get("lastName"));
        reconData.put("EDIPI", (String)oktaData.get("edipiNum"));
        reconData.put("Title", (String)oktaData.get("title"));
        reconData.put("User ID", (String)oktaData.get("userId"));
        reconData.put("__NAME__", (String)oktaData.get("login"));
        reconData.put("User Name", (String)oktaData.get("email"));
        reconData.put("IT Resource Name", this.itResourceName);
        reconData.put("Object Id", (String)oktaData.get("id"));
        reconData.put("Amps Manager", (String)oktaData.get("manager"));
        reconData.put("RABBITCompany", (String)oktaData.get("rabbitcompany"));
        reconData.put("Telephone Number", (String)oktaData.get("primaryPhone"));
        reconData.put("Amps Organization", (String)oktaData.get("organization"));
        reconData.put("Locality Name", (String)oktaData.get("location"));
        reconData.put("Middle Name", (String)oktaData.get("middleName"));
        reconData.put("Department", (String)oktaData.get("department"));
        
        String oktaStatus = (String) oktaData.get("status");
        if ("ACTIVE".equalsIgnoreCase(oktaStatus)) {
            reconData.put("Status", "Enabled");
        } else {
            reconData.put("Status", "Disabled");
        }

        // Process Groups
        List<Map<String, Serializable>> bulkChildren = new ArrayList<>();
        if (groups != null) {
            logger.info("Processing " + groups.size() + " group memberships.");
            for (Map group : groups) {
                if (group == null) continue;
                Object grpIdObj = group.get("id");
                if (grpIdObj == null) continue;
                
                String prefixedGroupId = itResourceKey + "~" + grpIdObj.toString();
                
                Map<String, Serializable> child = new HashMap<>();
                child.put("Group Name", prefixedGroupId);
                bulkChildren.add(child);
            }
        } else {
            logger.warn("Groups list was null. No group memberships will be processed.");
        }

        // Submit to OIM
        Map<String, List<Map<String, Serializable>>> childData = new HashMap<>();
        childData.put("Groups", bulkChildren);
        InputData event = new InputData(reconData, childData, true, ChangeType.CHANGELOG, null);
        InputData[] ipdata = new InputData[1];
        ipdata[0] = event;
        BatchAttributes attrs = new BatchAttributes("Okta", null);

        logger.info("Submitting reconciliation event to OIM...");
        ReconciliationResult result = this.oimReconOp.createReconciliationEvents(attrs, ipdata);
        
        if (result != null && result.getFailedResult().size() > 0) {
            logger.error("OIM Reconciliation API reported a failure. Size: " + result.getFailedResult().size());
        } else {
            logger.info("Reconciliation event submitted successfully.");
        }
    }

    public User getUser(String userLogin) throws Exception {
        User user = null;
        try {
            user = oimUserOp.getDetails(userLogin, null, true);
        } catch (NoSuchUserException ex) {
            logger.error("NoSuchUserException in getUser: " + userLogin, ex);
            throw ex;
        } catch (Exception ex) {
            logger.error("Exception in getUser: " + userLogin, ex);
            throw ex;
        }
        return user;
    }

    private void validate(HashMap hm) throws Exception {
        this.applicationName = (String) hm.get("Application Name");
        if (this.applicationName == null || this.applicationName.isEmpty()) {
            throw new Exception("Invalid OIM appName");
        }
        String userIdParam = (String) hm.get("DLA UserId");
        if (userIdParam == null || userIdParam.isEmpty()) {
            throw new Exception("Invalid Okta userId");
        }
        this.userId = userIdParam;
        try {
            this.oimUserOp = Platform.getService(UserManager.class);
        } catch (Exception e) {
            logger.error("OIMERROR:" + e.getMessage(), e);
            throw new Exception("Failed to get OIM User");
        }
    }

    @Override
    public HashMap getAttributes() {
        return null;
    }

    @Override
    public void setAttributes() {
        // Not implemented
    }
}
