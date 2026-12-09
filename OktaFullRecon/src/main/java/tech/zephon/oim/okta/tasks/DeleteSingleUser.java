/*
 * Scheduled task to delete a single user from Okta.
 */
package tech.zephon.oim.okta.tasks;

import com.thortech.util.logging.Logger;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import tech.zephon.oim.okta.utils.ClientHandler;
import tech.zephon.oim.okta.utils.OktaUserOperations;
import oracle.iam.application.api.ApplicationManager;
import oracle.iam.application.vo.Application;
import oracle.iam.application.vo.Attribute;
import oracle.iam.application.vo.BasicAttribute;
import oracle.iam.platform.Platform;
import oracle.iam.scheduler.vo.TaskSupport;
/**
 *
 * @author
 */
public class DeleteSingleUser extends TaskSupport {
    
    private String applicationName = "Okta";
    private String userGuid;
    private String oktaUserId;
    private String oktaUserEmail;
    private Map<String, Object> authParams = new HashMap();
    private Logger logger = Logger.getLogger(DeleteSingleUser.class.getName());

    @Override
    public void execute(HashMap hm) throws Exception {
        List<Attribute> advattrs = null;
        List<BasicAttribute> battrs = null;

        logger.info("---------- Okta Delete Single User Starting: " + new Date());

        // validate parameters from task def
        try {
            this.validate(hm);
        } catch (Exception e) {
            logger.error("Invalid parameters:" + e.getMessage());
            throw new RuntimeException(e);
        }

        // get Auth Credentials
        try {
            ApplicationManager ams = Platform.getService(ApplicationManager.class);
            Application app = ams.getApplication(this.applicationName);
            
            advattrs = app.getAdvanceConfig();
            battrs = app.getBasicConfig();
            this.authParams = ClientHandler.createAuthParams(advattrs, battrs);
        } catch (Exception e) {
            logger.error("ERROR:" + e.getMessage(), e);
            throw new RuntimeException(e);
        }

        logger.debug("OKTA AuthParams:" + this.authParams);
        if (this.authParams == null || this.authParams.isEmpty()) {
            logger.error("ERROR Getting Authentication Parms:");
            throw new RuntimeException("ERROR Getting Authentication Parms");
        }

        logger.info("Attempting to delete Okta user with GUID: " + this.userGuid);

        OktaUserOperations userOps = new OktaUserOperations(this.authParams);

        // perform Safety Check and Deletion
        try {
            Map user = userOps.getUserByGuid(this.userGuid);

            if (user == null || user.isEmpty()) {
                throw new RuntimeException("Invalid Okta User");
            }

            String actualEmail = (String) user.get("email");
            String actualUserId = (String) user.get("userId");

            if (!this.oktaUserEmail.equalsIgnoreCase(actualEmail) || !this.oktaUserId.equalsIgnoreCase(actualUserId)) {
                logger.error("Provided identifiers do not match the user found with the GUID.");
                throw new RuntimeException();
            }
            // delete 
            logger.info("Step 1: Sending deprovision request for user GUID: " + this.userGuid);
            userOps.delUserByGuid(this.userGuid);

            // delete again
            logger.info("Step 2: Sending permanent deletion request for user GUID: " + this.userGuid);
            userOps.delUserByGuid(this.userGuid);

            logger.info("Successfully sent both deprovision and delete requests for user GUID: " + this.userGuid);


        } catch (Exception e) {
            logger.error("ERROR during delete operation for GUID: " + this.userGuid, e);
            throw new RuntimeException(e);
        }

        logger.info("------------------------ Okta Delete Single User Ending: " + new Date());
    }

    private void validate(HashMap hm) throws Exception {
        // validate Okta User GUID
        this.userGuid = (String) hm.get("Okta User GUID");
        if (this.userGuid == null || this.userGuid.isEmpty()) {
            throw new Exception("Required parameter 'Okta User GUID' is missing.");
        }

        // validate Okta User ID 
        this.oktaUserId = (String) hm.get("Okta User ID");
        if (this.oktaUserId == null || this.oktaUserId.isEmpty()) {
            throw new Exception("Required parameter 'Okta User ID' is missing.");
        }

        // validate Okta User Email 
        this.oktaUserEmail = (String) hm.get("Okta User Email");
        if (this.oktaUserEmail == null || this.oktaUserEmail.isEmpty()) {
            throw new Exception("Required parameter 'Okta User Email' is missing.");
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
