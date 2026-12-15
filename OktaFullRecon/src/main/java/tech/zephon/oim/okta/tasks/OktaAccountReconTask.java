package tech.zephon.oim.okta.tasks;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import oracle.iam.application.api.ApplicationManager;
import oracle.iam.application.vo.Application;
import oracle.iam.application.vo.Form;
import oracle.iam.application.vo.SchemaAttribute;
import oracle.iam.connectors.icfcommon.FieldMapping;
import oracle.iam.connectors.icfcommon.FieldMapping.FieldFlag;
import oracle.iam.connectors.icfcommon.Lookup;
import oracle.iam.connectors.icfcommon.recon.AbstractReconTask;
import oracle.iam.connectors.icfcommon.recon.ReconEvent;
import oracle.iam.platform.Platform;
import org.identityconnectors.common.StringUtil;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.OperationOptions;
import org.identityconnectors.framework.common.objects.OperationOptionsBuilder;

public abstract class OktaAccountReconTask extends AbstractReconTask {

    protected static final String OP_UPDATED_AFTER = "updatedAfter";

    protected final Application getApplication() throws Exception {
        String applicationName = getParameter(TPAR_APPLICATION_NAME, true);
        Application app = Platform.getService(ApplicationManager.class).getApplication(applicationName);
        if (app == null) {
            throw new IllegalStateException("OIG application not found: " + applicationName);
        }
        return app;
    }

    protected final Form getAccountSchema(Application app) {
        if (app.getObjectClass() != null) {
            for (oracle.iam.application.vo.ObjectClass objectType : app.getObjectClass()) {
                if (getObjectType().equals(objectType.getName()) && objectType.getForm() != null) {
                    return objectType.getForm();
                }
            }
        }
        throw new IllegalStateException("No schema form for object type " + getObjectType()
                + " in OIG application " + app.getApplicationName());
    }

    protected final GroupMapping resolveGroupMapping(Form accountForm, Lookup reconFields) {
        return GroupMapping.resolve(accountForm, reconFields,
                getParameter("Group Child Form", false), getParameter("Group Recon Field", false));
    }

    protected final ReconEvent buildEvent(ConnectorObject account, Lookup reconFields,
            GroupMapping groups, List<String> prefixedGroupIds) {
        ReconEvent event = new ReconEvent(account, reconFields, getResourceConfig().getITResource(),
                getReconciliationService().getDefaultDateFormat());
        groups.apply(event, prefixedGroupIds);
        return event;
    }

    /**
     * Builds OperationOptions omitting the multi-valued {@code groups} attribute (since
     * group memberships are supplied separately from the staging snapshot or direct API)
     * and optionally passing {@code updatedAfter} so {@code OktaConnector} can push
     * incremental {@code lastUpdated gt "..."} filters down to Okta.
     */
    protected final OperationOptions buildAccountAttributesToGet(Long updatedAfterMillis) {
        OperationOptions base = buildAttributesToGet();
        OperationOptionsBuilder builder = new OperationOptionsBuilder();
        if (base != null && base.getOptions() != null) {
            for (Map.Entry<String, Object> entry : base.getOptions().entrySet()) {
                if (!OperationOptions.OP_ATTRIBUTES_TO_GET.equals(entry.getKey())) {
                    builder.setOption(entry.getKey(), entry.getValue());
                }
            }
        }
        if (base != null && base.getAttributesToGet() != null) {
            List<String> filtered = new ArrayList<>();
            for (String attr : base.getAttributesToGet()) {
                if (!"groups".equalsIgnoreCase(attr)) {
                    filtered.add(attr);
                }
            }
            builder.setAttributesToGet(filtered);
        }
        if (updatedAfterMillis != null) {
            builder.setOption(OP_UPDATED_AFTER, updatedAfterMillis);
        }
        return builder.build();
    }

    static final class GroupMapping {
        private final String childForm;
        private final String field;

        private GroupMapping(String childForm, String field) {
            this.childForm = childForm;
            this.field = field;
        }

        static GroupMapping resolve(Form accountForm, Lookup reconFields, String formOverride, String fieldOverride) {
            List<GroupMapping> matches = new ArrayList<>();
            List<Form> children = accountForm.getForm() == null ? Collections.emptyList() : accountForm.getForm();
            for (Map.Entry<String, String> entry : reconFields.toMap().entrySet()) {
                FieldMapping mapping = new FieldMapping(entry.getKey(), entry.getValue());
                if (!mapping.isChildForm() || !mapping.getFieldFlags().contains(FieldFlag.LOOKUP)
                        || mapping.getFieldFlags().contains(FieldFlag.IGNORE)
                        || (StringUtil.isNotBlank(formOverride) && !formOverride.trim().equals(mapping.getChildForm()))
                        || (StringUtil.isNotBlank(fieldOverride) && !fieldOverride.trim().equals(mapping.getFieldLabel()))) {
                    continue;
                }
                for (Form child : children) {
                    if (mapping.getChildForm().equals(child.getName()) && child.getSchemaAttribute() != null) {
                        for (SchemaAttribute attr : child.getSchemaAttribute()) {
                            if (Boolean.TRUE.equals(attr.isEntitlement()) && Boolean.TRUE.equals(attr.isReconcileable())
                                    && mapping.getFieldLabel().equals(attr.getDisplayName())) {
                                matches.add(new GroupMapping(mapping.getChildForm(), mapping.getFieldLabel()));
                            }
                        }
                    }
                }
            }
            if (matches.size() != 1) {
                throw new IllegalStateException("Expected one reconciled group entitlement lookup in account form "
                        + accountForm.getName() + " but found " + matches
                        + ". Check the OIG Recon Attribute Map and the optional Group Child Form and Group Recon Field parameters.");
            }
            return matches.get(0);
        }

        void apply(ReconEvent event, List<String> prefixedGroupIds) {
            List<Map<String, Object>> rows = new ArrayList<>(prefixedGroupIds.size());
            for (String group : prefixedGroupIds) {
                Map<String, Object> row = new HashMap<>(2);
                row.put(field, group);
                rows.add(row);
            }
            // An empty child list clears memberships when the source has none.
            event.getMultiFields().put(childForm, rows);
        }

        @Override
        public String toString() {
            return childForm + " -> " + field;
        }
    }
}
