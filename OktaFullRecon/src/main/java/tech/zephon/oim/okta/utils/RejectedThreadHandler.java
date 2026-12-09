/*
 * To change this license header, choose License Headers in Project Properties.
 * To change this template file, choose Tools | Templates
 * and open the template in the editor.
 */
package tech.zephon.oim.okta.utils;

import com.thortech.util.logging.Logger;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;

/**
 *
 * @author Frederick.Forester
 */
public class RejectedThreadHandler implements RejectedExecutionHandler {
    
    private Logger logger = Logger.getLogger(RejectedThreadHandler.class.getName());

    @Override
    public void rejectedExecution(Runnable r, ThreadPoolExecutor executor) {
        
        logger.error("Rejected Thread:" + r.toString());
    }
    
}
