package org.identityconnectors.okta;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.identityconnectors.common.logging.Log;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.exceptions.ConnectorException;
import org.identityconnectors.framework.common.exceptions.ConnectorIOException;
import org.identityconnectors.framework.common.exceptions.UnknownUidException;
import org.identityconnectors.framework.common.objects.Attribute;
import org.identityconnectors.framework.common.objects.AttributeInfoBuilder;
import org.identityconnectors.framework.common.objects.AttributeUtil;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.ConnectorObjectBuilder;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.ObjectClassInfoBuilder;
import org.identityconnectors.framework.common.objects.OperationOptions;
import org.identityconnectors.framework.common.objects.OperationalAttributes;
import org.identityconnectors.framework.common.objects.ResultsHandler;
import org.identityconnectors.framework.common.objects.Schema;
import org.identityconnectors.framework.common.objects.SchemaBuilder;
import org.identityconnectors.framework.common.objects.Uid;
import org.identityconnectors.framework.common.objects.filter.AndFilter;
import org.identityconnectors.framework.common.objects.filter.EqualsFilter;
import org.identityconnectors.framework.common.objects.filter.Filter;
import org.identityconnectors.framework.common.objects.filter.FilterTranslator;
import org.identityconnectors.framework.common.objects.filter.GreaterThanFilter;
import org.identityconnectors.framework.spi.Configuration;
import org.identityconnectors.framework.spi.ConnectorClass;
import org.identityconnectors.framework.spi.PoolableConnector;
import org.identityconnectors.framework.spi.operations.CreateOp;
import org.identityconnectors.framework.spi.operations.SchemaOp;
import org.identityconnectors.framework.spi.operations.SearchOp;
import org.identityconnectors.framework.spi.operations.TestOp;
import org.identityconnectors.framework.spi.operations.UpdateAttributeValuesOp;
import org.identityconnectors.framework.spi.operations.UpdateOp;

@ConnectorClass(
        configurationClass = OktaConfiguration.class,
        displayNameKey = "connector.display",
        messageCatalogPaths = "org/identityconnectors/okta/Messages")
public final class OktaConnector implements PoolableConnector, SchemaOp, TestOp, SearchOp<OktaConnector.OktaQuery>,
        CreateOp, UpdateOp, UpdateAttributeValuesOp {
    private static final Log LOG = Log.getLog(OktaConnector.class);
    private static final String ENABLE = OperationalAttributes.ENABLE_NAME;
    private static final String STATUS = "status";
    private static final String LAST_UPDATED = "lastUpdated";
    private static final String GROUPS = "groups";
    private static final String OP_UPDATED_AFTER = "updatedAfter";
    private static final DateTimeFormatter OKTA_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final ObjectClass GROUP = new ObjectClass("__GROUP__");
    private static final Set<String> REQUIRED_PROFILE = new HashSet<>(Arrays.asList("firstName", "lastName", "email"));
    private static final Map<String, String> STANDARD_PROFILE = standardProfileAttributes();

    private OktaConfiguration configuration;
    private OktaClient client;
    private Map<String, String> profileFields = STANDARD_PROFILE;

    @Override
    public void init(Configuration configuration) {
        OktaConfiguration settings = (OktaConfiguration) configuration;
        settings.validate();
        client = new OktaClient(settings);
        profileFields = profileAttributes(settings.getCustomProfileAttributes());
        this.configuration = settings;
    }

    @Override
    public Configuration getConfiguration() {
        return configuration;
    }

    @Override
    public void dispose() {
        client = null;
        configuration = null;
        profileFields = STANDARD_PROFILE;
    }

    @Override
    public void checkAlive() {
        if (client == null) {
            throw new ConnectorIOException("The Okta connector is not initialized.");
        }
    }

    @Override
    public void test() {
        readUsers(client.list(client.usersPage(1)));
    }

    @Override
    public Schema schema() {
        ObjectClassInfoBuilder account = new ObjectClassInfoBuilder().setType(ObjectClass.ACCOUNT_NAME);
        account.addAttributeInfo(new AttributeInfoBuilder(Uid.NAME).setCreateable(false).setUpdateable(false)
                .setGenerated(true).build());
        account.addAttributeInfo(new AttributeInfoBuilder(Name.NAME).setRequired(true).build());
        account.addAttributeInfo(new AttributeInfoBuilder(ENABLE, Boolean.class).build());
        account.addAttributeInfo(new AttributeInfoBuilder(GROUPS).setMultiValued(true).build());
        for (String name : profileFields.values()) {
            account.addAttributeInfo(new AttributeInfoBuilder(name).setRequired(REQUIRED_PROFILE.contains(name)).build());
        }
        for (String name : Arrays.asList(STATUS, LAST_UPDATED)) {
            account.addAttributeInfo(new AttributeInfoBuilder(name).setCreateable(false).setUpdateable(false).build());
        }
        SchemaBuilder schema = new SchemaBuilder(OktaConnector.class);
        schema.defineObjectClass(account.build());
        ObjectClassInfoBuilder groups = new ObjectClassInfoBuilder().setType(GROUP.getObjectClassValue());
        groups.addAttributeInfo(new AttributeInfoBuilder(Uid.NAME).setCreateable(false).setUpdateable(false)
                .setGenerated(true).build());
        groups.addAttributeInfo(new AttributeInfoBuilder(Name.NAME).setRequired(true).build());
        schema.defineObjectClass(groups.build());
        return schema.build();
    }

    @Override
    public Uid create(ObjectClass objectClass, Set<Attribute> attributes, OperationOptions options) {
        requireAccount(objectClass);
        ObjectNode profile = buildProfile(attributes);
        requireText(profile, "login");
        for (String name : REQUIRED_PROFILE) {
            requireText(profile, name);
        }
        if (LOG.isOk()) {
            LOG.ok("Creating Okta user with profile values: {0}", profile);
        }
        Boolean enabled = enabledValue(attributes);
        boolean activate = enabled == null ? configuration.getActivateOnCreate() : enabled;
        String uid = responseText(client.createUser(profile, activate), "id");
        List<String> groupIds = groupValues(attributes);
        for (String groupId : groupIds) {
            client.addUserToGroup(groupId, uid);
        }
        return new Uid(uid);
    }

    @Override
    public Uid update(ObjectClass objectClass, Uid uid, Set<Attribute> attributes, OperationOptions options) {
        requireAccount(objectClass);
        String id = uid.getUidValue();
        ObjectNode profile = buildProfile(attributes);
        if (profile.size() > 0 && LOG.isOk()) {
            LOG.ok("Updating Okta user {0} with profile values: {1}", id, profile);
        }
        Boolean enable = enabledValue(attributes);
        String transition = null;
        if (enable != null) {
            JsonNode user = client.findUser(id);
            if (user == null) {
                throw new UnknownUidException(uid, objectClass);
            }
            transition = transition(user, enable);
        }
        if (profile.size() > 0) {
            client.updateUser(id, profile);
        }
        if (AttributeUtil.find(GROUPS, attributes) != null) {
            updateGroups(id, groupValues(attributes));
        }
        if (transition != null) {
            client.lifecycle(id, transition);
        }
        return uid;
    }

    @Override
    public Uid addAttributeValues(ObjectClass objectClass, Uid uid, Set<Attribute> valuesToAdd, OperationOptions options) {
        requireAccount(objectClass);
        requireGroupsOnly(valuesToAdd);
        String id = uid.getUidValue();
        for (String groupId : groupValues(valuesToAdd)) {
            client.addUserToGroup(groupId, id);
        }
        return uid;
    }

    @Override
    public Uid removeAttributeValues(ObjectClass objectClass, Uid uid, Set<Attribute> valuesToRemove, OperationOptions options) {
        requireAccount(objectClass);
        requireGroupsOnly(valuesToRemove);
        String id = uid.getUidValue();
        for (String groupId : groupValues(valuesToRemove)) {
            client.removeUserFromGroup(groupId, id);
        }
        return uid;
    }

    private static void requireGroupsOnly(Set<Attribute> attributes) {
        for (Attribute attribute : attributes) {
            if (!AttributeUtil.namesEqual(GROUPS, attribute.getName())) {
                throw new UnsupportedOperationException(
                        "Incremental attribute value updates are only supported for groups: " + attribute.getName());
            }
        }
    }

    @Override
    public FilterTranslator<OktaQuery> createFilterTranslator(ObjectClass objectClass, OperationOptions options) {
        requireSupported(objectClass);
        return filter -> {
            OktaQuery query = GROUP.equals(objectClass) ? translateGroupFilter(filter) : translateAccountFilter(filter);
            return Collections.singletonList(query);
        };
    }

    @Override
    public void executeQuery(ObjectClass objectClass, OktaQuery query, ResultsHandler handler, OperationOptions options) {
        requireSupported(objectClass);
        if (GROUP.equals(objectClass)) {
            searchGroups(query == null ? null : query.uid, handler);
            return;
        }
        if (query != null && query.uid != null) {
            JsonNode user = client.findUser(query.uid);
            if (user != null) {
                handler.handle(toAccount(user, options));
            }
            return;
        }

        String filterExpr = effectiveUserFilter(query, options);
        URI page = filterExpr == null
                ? client.usersPage(configuration.getPageSize())
                : client.usersFilteredPage(configuration.getPageSize(), filterExpr);
        Set<URI> visited = new HashSet<>();
        while (page != null) {
            if (!visited.add(page)) {
                throw new ConnectorIOException("Okta returned a repeated Users API pagination link.");
            }
            OktaClient.Response response = client.list(page);
            for (JsonNode user : readUsers(response)) {
                if (!handler.handle(toAccount(user, options))) {
                    return;
                }
            }
            page = client.nextPage(page, response);
        }
    }

    private void searchGroups(String uid, ResultsHandler handler) {
        if (uid != null) {
            JsonNode group = client.findGroup(uid);
            if (group != null) {
                handler.handle(toGroup(group));
            }
            return;
        }
        URI page = client.groupsPage(configuration.getPageSize());
        Set<URI> visited = new HashSet<>();
        while (page != null) {
            if (!visited.add(page)) {
                throw new ConnectorIOException("Okta returned a repeated Groups API pagination link.");
            }
            OktaClient.Response response = client.listGroups(page);
            JsonNode groups = OktaClient.json(response);
            if (!groups.isArray()) {
                throw new ConnectorIOException("Okta returned an unexpected Groups API response.");
            }
            for (JsonNode group : groups) {
                if (!isManagedGroup(group)) {
                    continue;
                }
                ConnectorObject object = toGroup(group);
                if (!handler.handle(object)) {
                    return;
                }
            }
            page = client.nextPage(page, response);
        }
    }

    private static ConnectorObject toGroup(JsonNode group) {
        return new ConnectorObjectBuilder().setObjectClass(GROUP).setUid(responseText(group, "id"))
                .setName(responseText(group.path("profile"), "name")).build();
    }

    private static boolean isManagedGroup(JsonNode group) {
        return "OKTA_GROUP".equals(group.path("type").asText());
    }

    private void updateGroups(String uid, List<String> desired) {
        JsonNode current = client.userGroups(uid);
        if (!current.isArray()) {
            throw new ConnectorIOException("Okta returned an unexpected user groups response.");
        }
        Set<String> currentIds = new HashSet<>();
        for (JsonNode group : current) {
            if (isManagedGroup(group)) {
                currentIds.add(responseText(group, "id"));
            }
        }
        Set<String> desiredIds = new HashSet<>(desired);
        for (String groupId : desiredIds) {
            if (!currentIds.contains(groupId)) {
                client.addUserToGroup(groupId, uid);
            }
        }
        for (String groupId : currentIds) {
            if (!desiredIds.contains(groupId)) {
                client.removeUserFromGroup(groupId, uid);
            }
        }
    }

    private static List<String> groupValues(Set<Attribute> attributes) {
        Attribute attribute = AttributeUtil.find(GROUPS, attributes);
        if (attribute == null || attribute.getValue() == null) {
            return Collections.emptyList();
        }
        List<String> values = new ArrayList<>();
        for (Object value : attribute.getValue()) {
            if (!(value instanceof String) || ((String) value).trim().isEmpty()) {
                throw new IllegalArgumentException("groups must contain non-empty Okta group IDs.");
            }
            values.add((String) value);
        }
        return values;
    }

    private static JsonNode readUsers(OktaClient.Response response) {
        JsonNode users = OktaClient.json(response);
        if (!users.isArray()) {
            throw new ConnectorIOException("Okta returned an unexpected Users API response.");
        }
        return users;
    }

    private ConnectorObject toAccount(JsonNode user, OperationOptions options) {
        JsonNode profile = user.path("profile");
        String status = responseText(user, STATUS);
        ConnectorObjectBuilder builder = new ConnectorObjectBuilder().setObjectClass(ObjectClass.ACCOUNT)
                .setUid(responseText(user, "id")).setName(responseText(profile, "login"));
        builder.addAttribute(STATUS, status);
        builder.addAttribute(ENABLE, isEnabled(status));
        addText(builder, user, LAST_UPDATED);
        for (String name : profileFields.values()) {
            JsonNode value = profile.path(name);
            if (value.isTextual()) {
                builder.addAttribute(name, value.textValue());
            } else if (!value.isMissingNode() && !value.isNull()
                    && !STANDARD_PROFILE.containsKey(name.toLowerCase(Locale.ROOT))) {
                throw new ConnectorIOException("Configured Okta profile attribute " + name + " is not a string.");
            }
        }
        if (shouldFetchGroups(options)) {
            JsonNode memberships = client.userGroups(responseText(user, "id"));
            if (!memberships.isArray()) {
                throw new ConnectorIOException("Okta returned an unexpected user groups response.");
            }
            for (JsonNode group : memberships) {
                if (isManagedGroup(group)) {
                    builder.addAttribute(GROUPS, responseText(group, "id"));
                }
            }
        }
        return builder.build();
    }

    private static boolean shouldFetchGroups(OperationOptions options) {
        if (options == null || options.getAttributesToGet() == null) {
            return true;
        }
        for (String attr : options.getAttributesToGet()) {
            if (GROUPS.equalsIgnoreCase(attr)) {
                return true;
            }
        }
        return false;
    }

    private static void addText(ConnectorObjectBuilder builder, JsonNode object, String name) {
        if (object.path(name).isTextual()) {
            builder.addAttribute(name, object.get(name).textValue());
        }
    }

    private static OktaQuery translateGroupFilter(Filter filter) {
        if (filter instanceof EqualsFilter) {
            Attribute attribute = ((EqualsFilter) filter).getAttribute();
            if (AttributeUtil.namesEqual(Uid.NAME, attribute.getName())) {
                String uid = AttributeUtil.getStringValue(attribute);
                if (uid != null && !uid.trim().isEmpty()) {
                    return OktaQuery.byUid(uid);
                }
            }
        }
        return null;
    }

    private static OktaQuery translateAccountFilter(Filter filter) {
        if (filter == null) {
            return null;
        }
        if (filter instanceof EqualsFilter) {
            Attribute attribute = ((EqualsFilter) filter).getAttribute();
            if (AttributeUtil.namesEqual(Uid.NAME, attribute.getName())) {
                String uid = AttributeUtil.getStringValue(attribute);
                return uid == null || uid.trim().isEmpty() ? null : OktaQuery.byUid(uid);
            }
            if (AttributeUtil.namesEqual(Name.NAME, attribute.getName())) {
                String login = AttributeUtil.getStringValue(attribute);
                return login == null || login.trim().isEmpty()
                        ? null
                        : OktaQuery.byFilter("profile.login eq " + OktaClient.quoteFilterString(login));
            }
            return null;
        }
        if (filter instanceof GreaterThanFilter) {
            Attribute attribute = ((GreaterThanFilter) filter).getAttribute();
            if (LAST_UPDATED.equalsIgnoreCase(attribute.getName())) {
                String timestamp = toOktaTimestamp(AttributeUtil.getSingleValue(attribute));
                return timestamp == null ? null : OktaQuery.byFilter("lastUpdated gt \"" + timestamp + "\"");
            }
            return null;
        }
        if (filter instanceof AndFilter) {
            AndFilter and = (AndFilter) filter;
            OktaQuery left = translateAccountFilter(and.getLeft());
            OktaQuery right = translateAccountFilter(and.getRight());
            if (left != null && right != null && left.filterExpression != null && right.filterExpression != null) {
                return OktaQuery.byFilter("(" + left.filterExpression + ") and (" + right.filterExpression + ")");
            }
        }
        return null;
    }

    private static String effectiveUserFilter(OktaQuery query, OperationOptions options) {
        String filterExpr = query == null ? null : query.filterExpression;
        if (options != null && options.getOptions() != null) {
            Object rawUpdatedAfter = options.getOptions().get(OP_UPDATED_AFTER);
            if (rawUpdatedAfter != null) {
                String timestamp = toOktaTimestamp(rawUpdatedAfter);
                if (timestamp == null) {
                    throw new IllegalArgumentException("Invalid updatedAfter OperationOption value: " + rawUpdatedAfter);
                }
                String cutoffExpr = "lastUpdated gt \"" + timestamp + "\"";
                filterExpr = filterExpr == null ? cutoffExpr : "(" + filterExpr + ") and (" + cutoffExpr + ")";
            }
        }
        return filterExpr;
    }

    private static String toOktaTimestamp(Object value) {
        if (value instanceof Number) {
            return OKTA_TIMESTAMP.format(Instant.ofEpochMilli(((Number) value).longValue()));
        }
        if (value instanceof String) {
            String text = ((String) value).trim();
            if (text.isEmpty()) {
                return null;
            }
            if (text.matches("-?\\d+")) {
                try {
                    return OKTA_TIMESTAMP.format(Instant.ofEpochMilli(Long.parseLong(text)));
                } catch (NumberFormatException e) {
                    return null;
                }
            }
            try {
                return OKTA_TIMESTAMP.format(OffsetDateTime.parse(text).toInstant());
            } catch (DateTimeParseException e) {
                return null;
            }
        }
        return null;
    }

    static final class OktaQuery {
        final String uid;
        final String filterExpression;

        private OktaQuery(String uid, String filterExpression) {
            this.uid = uid;
            this.filterExpression = filterExpression;
        }

        static OktaQuery byUid(String uid) {
            return new OktaQuery(uid, null);
        }

        static OktaQuery byFilter(String filterExpression) {
            return new OktaQuery(null, filterExpression);
        }
    }

    private ObjectNode buildProfile(Set<Attribute> attributes) {
        ObjectNode profile = OktaClient.JSON.createObjectNode();
        for (Attribute attribute : attributes) {
            String name = attribute.getName();
            if (AttributeUtil.namesEqual(ENABLE, name) || AttributeUtil.namesEqual(GROUPS, name)) {
                continue;
            }
            String field = AttributeUtil.namesEqual(Name.NAME, name) ? "login" : profileFields.get(name.toLowerCase(Locale.ROOT));
            if (field == null) {
                throw new IllegalArgumentException("Unsupported writable Okta account attribute: " + name);
            }
            Object value = singleValue(attribute);
            if (value != null && !(value instanceof String)) {
                throw new IllegalArgumentException(name + " must be a string.");
            }
            profile.put(field, (String) value);
            if ("login".equals(field) || REQUIRED_PROFILE.contains(field)) {
                requireText(profile, field);
            }
        }
        return profile;
    }

    private static Boolean enabledValue(Set<Attribute> attributes) {
        Attribute attribute = AttributeUtil.find(ENABLE, attributes);
        if (attribute == null) {
            return null;
        }
        Object value = singleValue(attribute);
        if (!(value instanceof Boolean)) {
            throw new IllegalArgumentException(ENABLE + " must be a boolean.");
        }
        return (Boolean) value;
    }

    private static Object singleValue(Attribute attribute) {
        if (attribute.getValue() == null || attribute.getValue().isEmpty()) {
            return null;
        }
        if (attribute.getValue().size() != 1) {
            throw new IllegalArgumentException(attribute.getName() + " is single-valued.");
        }
        return attribute.getValue().get(0);
    }

    private static boolean isEnabled(String status) {
        switch (status) {
            case "ACTIVE":
            case "PROVISIONED":
            case "RECOVERY":
            case "PASSWORD_EXPIRED":
            case "LOCKED_OUT":
                return true;
            default:
                return false;
        }
    }

    private static String transition(JsonNode user, boolean enable) {
        String status = responseText(user, STATUS);
        if ("ACTIVE".equals(user.path("transitioningToStatus").asText())) {
            if (enable) {
                return null;
            }
            throw new ConnectorException("Disable is unavailable while Okta is activating this account.");
        }
        switch (status) {
            case "ACTIVE":
                return enable ? null : "suspend";
            case "SUSPENDED":
                return enable ? "unsuspend" : null;
            case "STAGED":
                return enable ? "activate" : null;
            case "DEPROVISIONED":
                if (!enable) {
                    return null;
                }
                break;
            case "PROVISIONED":
            case "RECOVERY":
            case "PASSWORD_EXPIRED":
            case "LOCKED_OUT":
                if (enable) {
                    return null;
                }
                break;
            default:
                break;
        }
        throw new ConnectorException("Okta does not support this enable/disable transition from status " + status + ".");
    }

    private static void requireAccount(ObjectClass objectClass) {
        if (!ObjectClass.ACCOUNT.equals(objectClass)) {
            throw new UnsupportedOperationException("Only the Okta account object class is supported.");
        }
    }

    private static void requireSupported(ObjectClass objectClass) {
        if (!ObjectClass.ACCOUNT.equals(objectClass) && !GROUP.equals(objectClass)) {
            throw new UnsupportedOperationException("Only Okta users and groups are supported.");
        }
    }

    private static void requireText(JsonNode profile, String name) {
        if (!profile.path(name).isTextual() || profile.get(name).textValue().trim().isEmpty()) {
            throw new IllegalArgumentException("Okta profile attribute " + name + " is required.");
        }
    }

    private static String responseText(JsonNode object, String name) {
        if (!object.path(name).isTextual() || object.get(name).textValue().isEmpty()) {
            throw new ConnectorIOException("Okta response is missing the account field " + name + ".");
        }
        return object.get(name).textValue();
    }

    static Map<String, String> profileAttributes(String[] customFields) {
        if (customFields == null || customFields.length == 0) {
            return STANDARD_PROFILE;
        }
        Map<String, String> attributes = new LinkedHashMap<>(STANDARD_PROFILE);
        for (String value : customFields) {
            if (value == null || value.trim().isEmpty()) {
                continue;
            }
            String name = value.trim();
            String key = name.toLowerCase(Locale.ROOT);
            if (AttributeUtil.isSpecialName(name) || "login".equals(key) || "id".equals(key)
                    || STATUS.equals(key) || LAST_UPDATED.toLowerCase(Locale.ROOT).equals(key)
                    || attributes.putIfAbsent(key, name) != null) {
                throw new ConfigurationException("Duplicate or reserved custom profile attribute: " + name);
            }
        }
        return Collections.unmodifiableMap(attributes);
    }

    private static Map<String, String> standardProfileAttributes() {
        Map<String, String> names = new LinkedHashMap<>();
        for (String name : Arrays.asList("firstName", "lastName", "email", "secondEmail", "mobilePhone",
                "primaryPhone", "displayName", "nickName", "title", "department", "organization", "division",
                "employeeNumber", "manager", "managerId", "userType", "costCenter", "streetAddress", "city",
                "state", "zipCode", "countryCode", "postalAddress", "preferredLanguage", "locale", "timezone",
                "honorificPrefix", "honorificSuffix", "middleName", "profileUrl")) {
            names.put(name.toLowerCase(Locale.ROOT), name);
        }
        return Collections.unmodifiableMap(names);
    }
}
