package tech.zephon.oim.okta.tasks;

import java.util.List;
import javax.naming.InitialContext;
import javax.sql.DataSource;
import oracle.iam.application.vo.Application;
import oracle.iam.application.vo.Form;
import oracle.iam.connectors.icfcommon.Lookup;
import oracle.iam.connectors.icfcommon.recon.ReconEvent;
import org.identityconnectors.common.logging.Log;
import org.identityconnectors.framework.api.ConnectorFacade;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.OperationOptions;
import org.identityconnectors.framework.common.objects.Uid;
import tech.zephon.oim.okta.utils.OktaGroupSnapshots;

public class OktaGroupChangeRecon extends OktaAccountReconTask {
    private static final Log LOG = Log.getLog(OktaGroupChangeRecon.class);
    private static final int PAGE_SIZE = 250;

    @Override
    protected String getObjectType() {
        return super.getObjectType().trim();
    }

    @Override
    protected void execute() {
        try {
            long resourceKey = Long.parseLong(getITResourceKey());
            DataSource dataSource = (DataSource) new InitialContext().lookup("jdbc/ApplicationDBDS");
            OktaGroupSnapshots snapshots = new OktaGroupSnapshots(dataSource);
            try (OktaGroupSnapshots.LockedSnapshot snapshot = snapshots.lock(resourceKey)) {
                processPending(snapshot);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Okta group change reconciliation failed", e);
        }
    }

    private void processPending(OktaGroupSnapshots.LockedSnapshot snapshot) throws Exception {
        long snapshotId = snapshot.publishedId();
        Application application = getApplication();
        Form accountForm = getAccountSchema(application);
        Lookup fields;
        try {
            fields = getReconFieldMapping();
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Could not resolve the Recon Attribute Map for OIG application "
                    + application.getApplicationName() + " and Object Type " + getObjectType()
                    + ". Use the same account Object Type as the working Okta Custom Search Recon job.", e);
        }
        GroupMapping groupMapping = resolveGroupMapping(accountForm, fields);
        ConnectorFacade connector = getConnectorFacade();
        OperationOptions options = buildAccountAttributesToGet(null);
        String lastUser = null;
        int submitted = 0;
        int unchanged = 0;
        int absent = 0;
        int failed = 0;
        while (!isStopped()) {
            List<String> users = snapshot.pendingUsers(lastUser, PAGE_SIZE);
            if (users.isEmpty()) break;
            for (String uid : users) {
                if (isStopped()) break;
                lastUser = uid;
                try {
                    ConnectorObject account = connector.getObject(getObjectClass(), new Uid(uid), options);
                    if (isStopped()) break;
                    if (account == null) {
                        // Account removal is handled by the deprovisioned-account reconciliation job.
                        LOG.warn("Okta account {0} no longer exists. Acknowledging its pending group change.", uid);
                        snapshot.acknowledge(uid);
                        absent++;
                        continue;
                    }
                    if (!uid.equals(account.getUid().getUidValue())) {
                        throw new IllegalStateException("The connector returned a different Okta user ID");
                    }
                    ReconEvent event = buildEvent(account, fields, groupMapping, snapshot.groupsForUser(uid));
                    Boolean eventCreated = getReconciliationService().processEvent(getResourceObjectName(), event);
                    if (eventCreated == null) {
                        throw new IllegalStateException("OIG did not return a reconciliation submission result");
                    }
                    // OIG returns false when its comparison finds matching account and child data.
                    snapshot.acknowledge(uid);
                    if (eventCreated) {
                        submitted++;
                    } else {
                        unchanged++;
                        LOG.ok("OIG already has matching reconciliation data for Okta account {0}", uid);
                    }
                } catch (Exception e) {
                    failed++;
                    LOG.error(e, "Okta group reconciliation for {0} is still pending", uid);
                }
            }
        }
        LOG.info("Okta snapshot {0}: {1} events submitted, {2} accounts already matched, {3} accounts absent, {4} users pending after errors",
                snapshotId, submitted, unchanged, absent, failed);
        if (failed > 0) {
            throw new IllegalStateException(failed + " Okta group changes remain pending for retry");
        }
    }
}
