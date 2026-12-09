/*
 * To change this license header, choose License Headers in Project Properties.
 * To change this template file, choose Tools | Templates
 * and open the template in the editor.
 */
package tech.zephon.oim.okta.tasks;

import tech.zephon.oim.okta.utils.OktaUserOperations;
import tech.zephon.oim.okta.utils.OktaReconOperations;
import tech.zephon.oim.okta.utils.OIMSql;
import tech.zephon.oim.okta.utils.ClientHandler;
import com.thortech.util.logging.Logger;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.naming.Context;
import javax.naming.InitialContext;
import javax.sql.DataSource;
import oracle.iam.application.api.ApplicationManager;
import oracle.iam.platform.Platform;
import oracle.iam.application.vo.Application;
import oracle.iam.application.vo.Attribute;
import oracle.iam.application.vo.BasicAttribute;
import oracle.iam.scheduler.vo.TaskSupport;

/**
 *
 * @author Frederick.Forester
 */

public class RemoveDeprovisionedAccounts extends TaskSupport {
    
    private Logger logger = Logger.getLogger(RemoveDeprovisionedAccounts.class.getName());

    private Map<String, Object> authParams = new HashMap();
    private DataSource oimDataSource;
    private OIMSql sqlHelper;
    
    private String applicationName;
    private Long objKey;
    private String itResourceName;
    
    @Override
    public void execute(HashMap hm) throws Exception 
    {
        List<Attribute> advattrs = null;
        List<BasicAttribute> battrs = null;
        Date now = new Date();
        logger.info("Starting:" + now);
        
        try {
            this.validate(hm);
        } catch (Exception e) {
            logger.error("ERROR:" + e.getMessage(),e);
            throw new RuntimeException(e);
        }
        sqlHelper = new OIMSql(this.oimDataSource);
        try
        {
            this.objKey = sqlHelper.getAppInstanceObjKey(applicationName);
            this.itResourceName = sqlHelper.getAppInstanceITresourceName(applicationName);
            logger.debug("Object:" + this.objKey);
            logger.debug("ITRES:" + this.itResourceName);
        }
        catch(Exception e)
        {
            logger.error("Invalid Application Name:" + e.getMessage());
            throw new RuntimeException(e);
        }
        
        try
        {
            ApplicationManager ams = Platform.getService(ApplicationManager.class);
            Application app = ams.getApplication(applicationName);
            advattrs = app.getAdvanceConfig();
            battrs = app.getBasicConfig();
            this.authParams = ClientHandler.createAuthParams(advattrs, battrs);
        }
        catch(Exception e)
        {
            logger.error("ERROR:" + e.getMessage(),e);
            throw new RuntimeException(e);
        }
        
        logger.debug("OKTA AuthParams:" + this.authParams);
        if (this.authParams == null || this.authParams.isEmpty())
        {
            logger.info("ERROR Getting Authentication Parms:");
            throw new RuntimeException("ERROR Getting Authentication Parms");
        }
        
        OktaReconOperations reconOps = new OktaReconOperations(this.authParams);
        reconOps.getAllDeprovisioned();
        List<Map> oktaUsers = reconOps.getOktaUsers();
        
        if (oktaUsers == null || oktaUsers.isEmpty())
        {
            logger.info("No Records in OKTA to Deprovision");
            return;
        }
        logger.debug("Deleting :" + oktaUsers.size());
        try {
            this.processAccounts(oktaUsers);
        } 
        catch (Exception e) 
        {
            logger.error("ERROR:" + e.getMessage(),e);
            throw new RuntimeException(e);
        }
        now = new Date();
        logger.info("Ending:" + now);
        
    }
    
    private void processAccounts(List<Map> oktaUsers) throws Exception
    {
        OktaUserOperations userOps = new OktaUserOperations(this.authParams);
        for(Map map : oktaUsers)
        {
            //logger.debug("Deleting OktaUser:" + map);
            String oktaGuid = (String)map.get("id");
            if (oktaGuid == null || oktaGuid.trim().isEmpty())
            {
                logger.error("Invalid Guid:" + map);
                continue;
            }
            
            try
            {
                logger.debug("Deleting OktaUser:" + oktaGuid);
                userOps.delUserByGuid(oktaGuid);
            }
            catch(Exception e)
            {
                logger.error("ERROR Deleting user:" + e.getMessage(),e);
                throw new Exception(e);
            }
           
        }
        
        for(Map map : oktaUsers)
        {
            String oktaGuid = (String)map.get("id");
            if (oktaGuid == null || oktaGuid.trim().isEmpty())
            {
                logger.error("Invalid Guid:" + map);
                continue;
            }
            String userId = (String)map.get("userId");
            Long usrKey = null;
            try {
                usrKey = this.sqlHelper.getUserKey(userId);
            } catch (Exception e) {
                logger.error("Invalid User. Skipping:" + userId + ":" + oktaGuid);
                continue;
            }
            try
            {
                List<Map> orcKeys = this.sqlHelper.getActiveAccountsForUser(usrKey, this.objKey, oktaGuid);
                if (orcKeys != null && !orcKeys.isEmpty())
                {
                    for(Map actMap : orcKeys)
                    {
                        
                        String status = (String)actMap.get("OST_STATUS");
                        Long orcKey = (Long)actMap.get("ORC_KEY");
                        logger.debug("Revoking account:" + actMap);
                        sqlHelper.revokeActiveAccount(orcKey, objKey, status);
                    }
                }
            }
            catch(Exception e)
            {
                logger.error("Error:" + e.getMessage(),e);
                throw new Exception(e);
            }
        }
    }
    
    private void validate(HashMap hm) throws Exception 
    {
        String appName = (String) hm.get("Application Name");
        if (appName == null || appName.isEmpty()) {
            throw new Exception("Invalid OIM appName");
        }
        this.applicationName = appName;
        
        String dataSourceName = (String) hm.get("OIM DataSource Name");
        if (dataSourceName == null || dataSourceName.isEmpty()) {
            throw new Exception("Invalid OIM Datasource Name");
        }
        try {
            Context context = new InitialContext();
            this.oimDataSource = (DataSource) context.lookup(dataSourceName);
        } catch (Exception e) {
            throw new Exception("Failed to get OIM Datasource");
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
