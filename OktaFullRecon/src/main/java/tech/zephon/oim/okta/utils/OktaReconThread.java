/*
 * To change this license header, choose License Headers in Project Properties.
 * To change this template file, choose Tools | Templates
 * and open the template in the editor.
 */
package tech.zephon.oim.okta.utils;

import com.thortech.util.logging.Logger;
import java.io.Serializable;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import oracle.iam.platform.Platform;
import oracle.iam.reconciliation.api.BatchAttributes;
import oracle.iam.reconciliation.api.ChangeType;
import oracle.iam.reconciliation.api.InputData;
import oracle.iam.reconciliation.api.ReconOperationsService;
import oracle.iam.reconciliation.api.ReconciliationResult;

/**
 *
 * @author Frederick.Forester
 */
public class OktaReconThread implements Runnable {

    private Logger logger = Logger.getLogger(OktaReconThread.class.getName());
    
    private ReconOperationsService reconOp;
    private BatchAttributes batchAttrs;
    private final int batchNumber;
    private List<Map> inputEvents;
    private InputData[] reconEvents;
    private BatchResult result;
    private String[] OKTA_ACTIVE_STATUS = {"ACTIVE","PROVISIONED"};
    private List<String> ACTIVE_USER = Arrays.asList(OKTA_ACTIVE_STATUS);
    private String itResourceName;

    public OktaReconThread(List<Map> inputEvents,int batchNumber,String itResournceName) 
    {
        logger.info("Creating Thread:" + inputEvents.size());
        if (inputEvents != null && !inputEvents.isEmpty())
        {
            this.inputEvents = inputEvents;
        }
        
        //this.reconOp = reconOp;
        //this.batchAttrs = batchAttrs;
        this.batchNumber = batchNumber;
        this.reconOp = Platform.getService(ReconOperationsService.class);
        this.reconEvents = new InputData[inputEvents.size()];
        this.itResourceName = itResournceName;
    }

    /*
    public void setReconEvents(InputData[] reconEvents) {
        this.reconEvents = reconEvents;
        logger.info("setReconEvents:" + reconEvents.length);
    }
    */
    
    
    
    @Override
    public void run() {
        
        logger.info("Starting Thread");
       
        if (this.reconEvents == null || this.reconEvents.length == 0)
        {
            logger.info("No Records. Ending Thread");
            return;
        }
        
        logger.debug("Processing records:" + this.inputEvents.size());
        
        if (this.reconOp == null)
        {
            logger.error("Invalid reconop");
            return;
        }
        if (batchAttrs == null)
        {
            logger.error("Invalid batchAttrs");
            return;
        }
        
        int recCntr = 0;
        for(Map record : this.inputEvents)
        {
            Map<String,List<Map<String,Serializable>>> childData = new HashMap();
            Map eventMap = this.createEvent(record);
            InputData event = new InputData(eventMap,childData,true,ChangeType.CHANGELOG,null);
            this.reconEvents[recCntr] = event;
            recCntr++;
        }
        
        try
        {
            ReconciliationResult result = this.reconOp.createReconciliationEvents(batchAttrs, reconEvents);
            if (result == null)
            {
                logger.error("Invalid result");
                return;
            }
            logger.info("Process events:" + result.getSuccessResult().size());
            if (result.getFailedResult().size() > 0)
            {
                logger.error("Process events:" + result.getFailedResult().size());
            }
            this.result = new BatchResult(batchNumber, result.getSuccessResult().size(), result.getFailedResult().size(), true, null);
        }
        catch(Exception e)
        {
            logger.error("RECON ERROR:" + e.getMessage(),e);
        }
        logger.debug("Ending Thread");
    }
    
    private Map createEvent(Map oktaData)
    {
        Map reconData =  new HashMap();
        
        String oktaStatus = (String)oktaData.get("status");
        if (this.ACTIVE_USER.contains(oktaStatus))
        {
            reconData.put("Status","Enabled");
        }
        else
        {
            logger.error("Invalid User Status:" + oktaData);
            return null;
        }
        
        reconData.put("Email",oktaData.get("email"));
        reconData.put("First Name",oktaData.get("firstName"));
        reconData.put("Last Name",oktaData.get("lastName"));
        reconData.put("EDIPI",oktaData.get("edipiNum"));
        reconData.put("Title",oktaData.get("title"));
        reconData.put("userId",oktaData.get("userId"));
        reconData.put("__NAME__",oktaData.get("login"));
        reconData.put("User Name",oktaData.get("email"));
        reconData.put("IT Resource Name",this.itResourceName);
        reconData.put("Object Id",oktaData.get("id"));
        logger.debug(("Recon data:" + reconData));
        return reconData;
        
    }
    
    public BatchResult getResult() {
        return result;
    }
    
    
    // Result class
    public static class BatchResult {
        private final int batchNumber;
        private final int totalRecords;
        private final int successfulRecords;
        private final boolean success;
        private final String errorMessage;
        
        public BatchResult(int batchNumber, int totalRecords, int successfulRecords, boolean success, String errorMessage) {
            this.batchNumber = batchNumber;
            this.totalRecords = totalRecords;
            this.successfulRecords = successfulRecords;
            this.success = success;
            this.errorMessage = errorMessage;
        }
        
        public int getBatchNumber() {
            return batchNumber;
        }
        
        public int getTotalRecords() {
            return totalRecords;
        }
        
        public int getSuccessfulRecords() {
            return successfulRecords;
        }
        
        public boolean isSuccess() {
            return success;
        }
        
        public String getErrorMessage() {
            return errorMessage;
        }
        
        @Override
        public String toString() {
            return "Batch " + batchNumber + ": " + successfulRecords + "/" + totalRecords + " records processed successfully";
        }
    }
}
