/*
 * Scheduled task to delete a single user from Okta.
 */
package tech.zephon.oim.okta.tasks;

import com.thortech.util.logging.Logger;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import tech.zephon.oim.okta.utils.ClientHandler;
import tech.zephon.oim.okta.utils.OktaUserOperations;
import oracle.iam.platform.Platform;
import oracle.iam.provisioning.api.ApplicationInstanceService;
/**
 *
 * @author
 */
public class DeleteSingleUser extends OktaRestTask {
    
    private String applicationName = "Okta";
    private String userGuid;
    private String oktaUserId;
    private String oktaUserEmail;
    private Map<String, Object> authParams = new HashMap();
    private Logger logger = Logger.getLogger(DeleteSingleUser.class.getName());

    @Override
    protected void execute() {
        logger.info("---------- Okta Delete Single User Starting: " + new Date());

        // validate parameters from task def
        try {
            this.validate(getAttributeMap());
        } catch (Exception e) {
            logger.error("Invalid parameters:" + e.getMessage());
            throw new RuntimeException(e);
        }

        // get Auth Credentials
        try {
            long itResourceKey = Platform.getService(ApplicationInstanceService.class)
                    .findApplicationInstanceByName(this.applicationName).getItResourceKey();
            this.authParams = ClientHandler.createAuthParams(getITResource(itResourceKey));
        } catch (Exception e) {
            logger.error("ERROR:" + e.getMessage(), e);
            throw new RuntimeException(e);
        }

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

    private void validate(Map<?, ?> hm) throws Exception {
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
