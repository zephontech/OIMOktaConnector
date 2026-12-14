package tech.zephon.oim.okta.tasks;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import oracle.iam.application.vo.Application;
import oracle.iam.application.vo.Form;
import oracle.iam.connectors.icfcommon.Lookup;
import oracle.iam.connectors.icfcommon.recon.ReconEvent;
import org.identityconnectors.common.StringUtil;
import org.identityconnectors.common.logging.Log;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.Uid;
import org.identityconnectors.framework.common.objects.filter.Filter;
import org.identityconnectors.framework.common.objects.filter.FilterBuilder;
import tech.zephon.oim.okta.utils.ClientHandler;
import tech.zephon.oim.okta.utils.OktaUserOperations;

public class ReconSingleUser extends OktaAccountReconTask {

    private static final Log LOG = Log.getLog(ReconSingleUser.class);

    @Override
    protected String getObjectType() {
        String objectType = getParameter(TPAR_OBJECT_TYPE, false);
        return StringUtil.isBlank(objectType) ? "User" : objectType.trim();
    }

    @Override
    protected void execute() {
        try {
            Application app = getApplication();
            Form accountForm = getAccountSchema(app);
            Lookup reconFields = getReconFieldMapping();
            GroupMapping groupMapping = resolveGroupMapping(accountForm, reconFields);
            String userId = getParameter("DLA UserId", true).trim();
            String itResourceKey = getITResourceKey();
            if (StringUtil.isBlank(userId) || StringUtil.isBlank(itResourceKey) || "0".equals(itResourceKey)) {
                throw new IllegalStateException("Single-user reconciliation requires a user ID and a valid OIG IT resource");
            }

            OktaUserOperations userOps = new OktaUserOperations(
                    ClientHandler.createAuthParams(getResourceConfig().getITResource()));
            try {
                ConnectorObject account = findAccount(accountForm, userOps, userId);
                List<String> groupIds = userOps.getGroupIdsForUser(account.getUid().getUidValue()).stream()
                        .map(id -> itResourceKey + "~" + id)
                        .collect(Collectors.toList());
                ReconEvent event = buildEvent(account, reconFields, groupMapping, groupIds);
                if (!isStopped()) {
                    if (!Boolean.TRUE.equals(getReconciliationService().processEvent(getResourceObjectName(), event))) {
                        throw new IllegalStateException("OIG did not accept the single-user reconciliation event");
                    }
                    LOG.info("Reconciled one Okta user with {0} memberships in {1}", groupIds.size(), groupMapping);
                }
            } finally {
                userOps.closeSharedHttpClient();
            }
        } catch (Exception e) {
            throw new IllegalStateException("Single-user Okta reconciliation failed", e);
        }
    }

    private ConnectorObject findAccount(Form accountForm, OktaUserOperations userOps, String userId) throws Exception {
        // The legacy DLA input is profile.userId when that attribute is on the account schema.
        boolean usesDlaId = accountForm.getSchemaAttribute() != null && accountForm.getSchemaAttribute().stream()
                .anyMatch(attribute -> "userId".equals(attribute.getName()));
        String guid = usesDlaId ? userOps.getUserGuidByDlaId(userId) : null;
        Filter filter = usesDlaId ? FilterBuilder.equalTo(new Uid(guid)) : FilterBuilder.equalTo(new Name(userId));

        List<ConnectorObject> matches = new ArrayList<>(2);
        getConnectorFacade().search(getObjectClass(), filter, account -> {
            if (usesDlaId ? guid.equals(account.getUid().getUidValue())
                    : userId.equalsIgnoreCase(account.getName().getNameValue())) {
                matches.add(account);
            }
            return matches.size() < 2 && !isStopped();
        }, buildAttributesToGet());
        if (matches.size() != 1) {
            throw new IllegalStateException("Expected exactly one matching Okta account, found " + matches.size());
        }
        return matches.get(0);
    }
}
