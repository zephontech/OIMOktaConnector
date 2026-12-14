package tech.zephon.oim.okta.tasks;

import com.thortech.xl.scheduler.tasks.SchedulerBaseTask;
import oracle.iam.connectors.icfcommon.ITResource;
import oracle.iam.connectors.icfcommon.service.ConfigurationService;
import oracle.iam.connectors.icfcommon.service.ServiceFactory;

abstract class OktaRestTask extends SchedulerBaseTask {

    protected final ITResource getITResource(long key) {
        if (key <= 0) {
            throw new IllegalStateException("Unable to resolve an IT resource for the selected OIM application.");
        }
        // Use the same server-side IT resource loader as Oracle's connector framework.
        return ServiceFactory.getService(ConfigurationService.class, getDataBase()).getITResource(key);
    }
}
