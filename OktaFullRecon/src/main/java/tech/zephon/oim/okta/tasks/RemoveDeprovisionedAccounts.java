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
import java.util.stream.Collectors;
import javax.naming.Context;
import javax.naming.InitialContext;
import javax.sql.DataSource;
import oracle.iam.application.api.ApplicationManager;
import oracle.iam.platform.Platform;
import oracle.iam.application.vo.Application;
import oracle.iam.application.vo.ObjectClass;
import oracle.iam.application.vo.SchemaAttribute;
import oracle.iam.provisioning.api.ApplicationInstanceService;
import oracle.iam.provisioning.vo.ApplicationInstance;
import oracle.iam.provisioning.vo.FormField;
import oracle.iam.provisioning.vo.FormInfo;

/**
 *
 * @author Frederick.Forester
 */

public class RemoveDeprovisionedAccounts extends OktaRestTask {
    
    private Logger logger = Logger.getLogger(RemoveDeprovisionedAccounts.class.getName());

    private Map<String, Object> authParams = new HashMap();
    private DataSource oimDataSource;
    private OIMSql sqlHelper;
    
    private String applicationName;
    private Long objKey;
    private String accountTable;
    private String guidColumn;
    
    @Override
    protected void execute()
    {
        Date now = new Date();
        logger.info("Starting:" + now);
        
        try {
            this.validate(getAttributeMap());
        } catch (Exception e) {
            logger.error("ERROR:" + e.getMessage(),e);
            throw new RuntimeException(e);
        }
        sqlHelper = new OIMSql(this.oimDataSource);
        try
        {
            ApplicationManager ams = Platform.getService(ApplicationManager.class);
            Application app = ams.getApplication(applicationName);
            if (app == null) {
                throw new IllegalStateException("OIG application not found: " + applicationName);
            }
            ApplicationInstance instance = Platform.getService(ApplicationInstanceService.class)
                    .findApplicationInstanceByName(applicationName);
            FormInfo accountForm = instance.getAccountForm();
            this.guidColumn = resolveGuidColumn(app, accountForm);
            this.accountTable = accountForm.getName();
            this.objKey = instance.getObjectKey();
            if (objKey <= 0) {
                throw new IllegalStateException("Invalid resource object for OIG application " + applicationName);
            }
            sqlHelper.validateAccountForm(accountTable, guidColumn);
            this.authParams = ClientHandler.createAuthParams(getITResource(instance.getItResourceKey()));
        }
        catch(Exception e)
        {
            logger.error("ERROR:" + e.getMessage(),e);
            throw new RuntimeException(e);
        }
        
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

    static String resolveGuidColumn(Application app, FormInfo accountForm) {
        if (accountForm == null || accountForm.getName() == null || accountForm.getFormFields() == null
                || app.getObjectClass() == null) {
            throw new IllegalStateException("Missing account form metadata for " + app.getApplicationName());
        }
        List<SchemaAttribute> uidFields = app.getObjectClass().stream().map(ObjectClass::getForm)
                .filter(form -> form != null && accountForm.getName().equalsIgnoreCase(form.getBackendName())
                        && form.getSchemaAttribute() != null)
                .flatMap(form -> form.getSchemaAttribute().stream())
                .filter(field -> "__UID__".equals(field.getName()) && Boolean.TRUE.equals(field.isReconcileable()))
                .collect(Collectors.toList());
        if (uidFields.size() != 1) {
            throw new IllegalStateException("Expected one reconciled __UID__ field for " + accountForm.getName());
        }
        SchemaAttribute uid = uidFields.get(0);
        String configuredColumn = uid.getUdColName();
        List<FormField> columns = accountForm.getFormFields().stream()
                .filter(field -> configuredColumn != null && !configuredColumn.trim().isEmpty()
                        ? configuredColumn.equalsIgnoreCase(field.getName())
                        : uid.getDisplayName() != null && uid.getDisplayName().equals(field.getLabel()))
                .collect(Collectors.toList());
        if (columns.size() != 1) {
            throw new IllegalStateException("Could not resolve the generated column for " + uid.getDisplayName()
                    + " in " + accountForm.getName());
        }
        return columns.get(0).getName();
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
                List<Map> orcKeys = this.sqlHelper.getActiveAccountsForUser(usrKey, this.objKey, oktaGuid,
                        this.accountTable, this.guidColumn);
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
    
    private void validate(Map<?, ?> hm) throws Exception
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
