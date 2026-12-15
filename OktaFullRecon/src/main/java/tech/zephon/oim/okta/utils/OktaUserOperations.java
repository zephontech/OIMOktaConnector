/*
 * To change this license header, choose License Headers in Project Properties.
 * To change this template file, choose Tools | Templates
 * and open the template in the editor.
 */
package tech.zephon.oim.okta.utils;

import java.net.URI;
import java.nio.charset.StandardCharsets;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.thortech.util.logging.Logger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.apache.http.Header;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.utils.URIBuilder;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.util.EntityUtils;


/**
 *
 * @author Frederick.Forester
 */
public class OktaUserOperations {

    private static final ObjectMapper JSON = new ObjectMapper();

    private Map<String, Object> authParams = new HashMap();

    private String GETUSER = "<HOST>/api/v1/users/<ID>";
    private String GETUSERBYEMAIL = "<HOST>/api/v1/users?search=profile.email%20eq%20%22<EMAIL>%22";
    private String GETUSERBYEDIPI = "<HOST>/api/v1/users?search=profile.edipiNum%20eq%20%22<EDIPI>%22";

    private String GETUSERSGROUPS = "<HOST>/api/v1/groups/<ID>/users?limit=1000";
    private String GETALLGROUPS = "<HOST>/api/v1/groups?limit=200";
    
    private String UPDPROFILEEMAIL
            = "{\"profile\":{\"email\":\"<NEWEMAIL>\"}}";

    private String UPDPROFILEEDIPI
            = "{\"profile\":{\"edipi\":\"<NEWEDIPI>\"}}";

    private String UPDPROFILEEDIEMAIL
            = "{\"profile\":{\"email\":\"<NEWEMAIL>\",\"edipi\":\"<NEWEDIPI>\"}}";

    private String UPDPROFILEUSERID
            = "{\"profile\":{\"userId\":\"<NEWUSERID>\"}}";

    private String hostName;
    private CloseableHttpClient sharedClient;
    private long sharedClientCreatedAtMs = 0L;
    // Refresh the shared OAuth2 Bearer token client every 25 minutes
    private static final long CLIENT_REFRESH_INTERVAL_MS = 25L * 60L * 1000L;

    private Logger logger = Logger.getLogger(OktaUserOperations.class.getName());

    public OktaUserOperations(Map<String, Object> authParams) {
        this.authParams = authParams;
        this.hostName = (String) this.authParams.get("host");
        logger.debug("Host:" + hostName);
    }

    private synchronized CloseableHttpClient getSharedHttpClient(boolean forceRefresh) {
        long now = System.currentTimeMillis();
        if (forceRefresh || this.sharedClient == null || (now - this.sharedClientCreatedAtMs) >= CLIENT_REFRESH_INTERVAL_MS) {
            closeSharedHttpClient();
            ClientHandler handler = new ClientHandler();
            this.sharedClient = handler.getHttpClient(this.authParams);
            this.sharedClientCreatedAtMs = now;
        }
        return this.sharedClient;
    }

    public synchronized void closeSharedHttpClient() {
        if (this.sharedClient != null) {
            try {
                this.sharedClient.close();
            } catch (Exception ignored) {
            }
            this.sharedClient = null;
            this.sharedClientCreatedAtMs = 0L;
        }
    }
    
    public List<String> getGroupIdsForUser(String userGuid) throws Exception {
        if (!userGuid.matches("00u[a-zA-Z0-9]+")) {
            throw new IllegalArgumentException("Invalid Okta user ID");
        }
        URI uri = new URIBuilder(hostName).setPath("/api/v1/users/" + userGuid + "/groups")
                .setParameter("limit", "200").build();
        List<String> ids = new ArrayList<>();
        for (JsonNode group : getAccountRecords(uri)) {
            String id = group.path("id").asText();
            if (id.trim().isEmpty()) {
                throw new IllegalStateException("Okta group response contains a record without an ID");
            }
            ids.add(id);
        }
        return ids;
    }

    public String getUserGuidByDlaId(String userId) throws Exception {
        URI uri = new URIBuilder(hostName).setPath("/api/v1/users")
                .setParameter("search", "profile.userId eq " + JSON.writeValueAsString(userId)).build();
        List<JsonNode> users = getAccountRecords(uri);
        if (users.size() != 1 || !userId.equalsIgnoreCase(users.get(0).path("profile").path("userId").asText())
                || users.get(0).path("id").asText().trim().isEmpty()) {
            throw new IllegalStateException("Expected exactly one Okta user with the configured DLA user ID");
        }
        return users.get(0).path("id").asText();
    }

    public String getUserGuidByLogin(String login) throws Exception {
        URI uri = new URIBuilder(hostName).setPath("/api/v1/users")
                .setParameter("filter", "profile.login eq " + JSON.writeValueAsString(login)).build();
        List<JsonNode> users = getAccountRecords(uri);
        if (users.size() != 1 || !login.equalsIgnoreCase(users.get(0).path("profile").path("login").asText())
                || users.get(0).path("id").asText().trim().isEmpty()) {
            throw new IllegalStateException("Expected exactly one Okta user with the configured login");
        }
        return users.get(0).path("id").asText();
    }

    private List<JsonNode> getAccountRecords(URI firstPage) throws Exception {
        List<JsonNode> records = new ArrayList<>();
        Set<URI> visited = new HashSet<>();
        URI page = firstPage;
        while (page != null) {
            if (!Objects.equals(firstPage.getScheme(), page.getScheme())
                    || !Objects.equals(firstPage.getAuthority(), page.getAuthority()) || !visited.add(page)) {
                throw new IllegalStateException("Invalid Okta pagination link");
            }
            boolean refresh = false;
            while (true) {
                try (CloseableHttpResponse response = getSharedHttpClient(refresh).execute(new HttpGet(page))) {
                    int status = response.getStatusLine().getStatusCode();
                    if (status == 401 && !refresh) {
                        refresh = true;
                        continue;
                    }
                    if (status != 200 || response.getEntity() == null) {
                        throw new IllegalStateException("Okta account or group lookup returned HTTP " + status);
                    }
                    JsonNode result = JSON.readTree(EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8));
                    if (result == null || !result.isArray()) {
                        throw new IllegalStateException("Okta account or group lookup did not return an array");
                    }
                    result.forEach(records::add);
                    String next = getNextPageUrl(response);
                    page = next == null ? null : page.resolve(next);
                    break;
                }
            }
        }
        return records;
    }

    public Map getUserByEdipi(String edipi) {
        ClientHandler handler = new ClientHandler();
        CloseableHttpClient client = handler.getHttpClient(this.authParams);
        String jsonMapString = "";
        String url = this.GETUSERBYEDIPI;
        url = url.replace("<HOST>", hostName);
        url = url.replace("<EDIPI>", edipi);
        String resp = handler.executeRequest(client, url, ClientHandler.HttpOperation.GET, jsonMapString, null);
        List<Map> records = OktaParser.parseOktaUser(resp);
        logger.debug("Records:" + records);
        if (!records.isEmpty()) {
            return records.get(0);
        }
        return null;
    }

    public Map getUserByEmail(String email) {
        ClientHandler handler = new ClientHandler();
        CloseableHttpClient client = handler.getHttpClient(this.authParams);
        String jsonMapString = "";
        String url = this.GETUSERBYEMAIL;
        url = url.replace("<HOST>", hostName);
        url = url.replace("<EMAIL>", email);
        String resp = handler.executeRequest(client, url, ClientHandler.HttpOperation.GET, jsonMapString, null);
        List<Map> records = OktaParser.parseOktaUser(resp);
        logger.debug("Records:" + records);
        if (!records.isEmpty()) {
            return records.get(0);
        }
        return null;
    }

    public Map getUserByGuid(String user) {
        String url = this.GETUSER;
        url = url.replace("<HOST>", hostName);
        ClientHandler handler = new ClientHandler();
        CloseableHttpClient client = handler.getHttpClient(this.authParams);
        String jsonMapString = "";
        url = url.replace("<ID>", user);
        String resp = handler.executeRequest(client, url, ClientHandler.HttpOperation.GET, jsonMapString, null);
        List<Map> records = OktaParser.parseOktaUser(resp);
        logger.debug("Records:" + records);
        if (!records.isEmpty()) {
            return records.get(0);
        }
        return null;
    }

    public Map delUserByGuid(String user) throws Exception {
        String url = this.GETUSER;
        url = url.replace("<HOST>", hostName);
        ClientHandler handler = new ClientHandler();
        CloseableHttpClient client = handler.getHttpClient(this.authParams);
        String jsonMapString = "";
        url = url.replace("<ID>", user);
        try {
            String resp = handler.executeRequest(client, url, ClientHandler.HttpOperation.DELETE, jsonMapString, null);
        } catch (Exception e) {
            throw e;
        }
        return null;
    }

    public Map updateEmail(String user, String email) {
        ClientHandler handler = new ClientHandler();
        CloseableHttpClient client = handler.getHttpClient(this.authParams);
        String jsonMapString = this.UPDPROFILEEMAIL.replace("<NEWEMAIL>", email);
        String url = this.GETUSER;
        url = url.replace("<HOST>", hostName);
        url = url.replace("<ID>", user);
        String resp = handler.executeRequest(client, url, ClientHandler.HttpOperation.POST, jsonMapString, null);
        List<Map> records = OktaParser.parseOktaUser(resp);
        if (!records.isEmpty()) {
            return records.get(0);
        }
        return null;
    }

    public Map updateEdipi(String user, String edipi) {
        ClientHandler handler = new ClientHandler();
        CloseableHttpClient client = handler.getHttpClient(this.authParams);
        String jsonMapString = this.UPDPROFILEEMAIL.replace("<NEWEDIPI>", edipi);
        String url = this.GETUSER;
        url = url.replace("<HOST>", hostName);
        url = url.replace("<ID>", user);
        String resp = handler.executeRequest(client, url, ClientHandler.HttpOperation.POST, jsonMapString, null);
        List<Map> records = OktaParser.parseOktaUser(resp);
        if (!records.isEmpty()) {
            return records.get(0);
        }
        return null;
    }

    public Map updateUserId(String user, String userId) {

        ClientHandler handler = new ClientHandler();
        CloseableHttpClient client = handler.getHttpClient(this.authParams);
        String jsonMapString = this.UPDPROFILEUSERID.replace("<NEWUSERID>", userId);
        String url = this.GETUSER;
        url = url.replace("<HOST>", hostName);
        url = url.replace("<ID>", user);
        String resp = handler.executeRequest(client, url, ClientHandler.HttpOperation.POST, jsonMapString, null);
        List<Map> records = OktaParser.parseOktaUser(resp);
        logger.debug("Record:" + records);
        if (!records.isEmpty()) {
            return records.get(0);
        }
        return null;
    }

    // used by insertOktaGroups
    public List<Map> getUserRoles(String guid) {
        CloseableHttpClient client = getSharedHttpClient(false);
        List<Map> allRecords = new ArrayList<>();

        String url = this.GETUSERSGROUPS;
        url = url.replace("<HOST>", hostName);
        url = url.replace("<ID>", guid);

        while (url != null && !url.isEmpty()) {

            HttpGet httpGet = new HttpGet(url);
            String jsonResp = null;

            try {
                CloseableHttpResponse response = client.execute(httpGet);
                int statusCode = response.getStatusLine().getStatusCode();
                if (statusCode == 401) {
                    response.close();
                    client = getSharedHttpClient(true);
                    response = client.execute(httpGet);
                }

                if (response.getEntity() != null) {
                    jsonResp = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
                }

                List<Map> pageRecords = OktaParser.parseOktaUserGroup(jsonResp);
                if (pageRecords != null && !pageRecords.isEmpty()) {
                    allRecords.addAll(pageRecords);
                }

                url = getNextPageUrl(response);
                response.close();

            } catch (Exception e) {
                logger.error("Error during Okta group members pagination: " + e.getMessage(), e);
                break;
            }
        }

        if (!allRecords.isEmpty()) {
            return allRecords;
        }
        return null;
    }

    /**
     * Streams group members page-by-page (1000 users/page) directly into the JDBC batch
     * inserter, reusing the shared HttpClient/Bearer token and avoiding building large
     * intermediate List<Map> collections in memory.
     */
    public int streamGroupMemberIds(String groupGuid, String prefixedGroupId, OktaGroupSnapshots.Draft batchInserter) throws Exception {
        CloseableHttpClient client = getSharedHttpClient(false);
        int insertedForGroup = 0;

        String url = this.GETUSERSGROUPS;
        url = url.replace("<HOST>", hostName);
        url = url.replace("<ID>", groupGuid);

        while (url != null && !url.isEmpty()) {
            HttpGet httpGet = new HttpGet(url);
            CloseableHttpResponse response = client.execute(httpGet);
            try {
                int statusCode = response.getStatusLine().getStatusCode();
                if (statusCode == 401) {
                    response.close();
                    client = getSharedHttpClient(true);
                    response = client.execute(httpGet);
                }

                String jsonResp = null;
                if (response.getEntity() != null) {
                    jsonResp = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
                }
                ClientHandler.checkStatus(response, jsonResp);

                List<String> userIds = OktaParser.parseOktaUserIds(jsonResp);
                for (int i = 0; i < userIds.size(); i++) {
                    batchInserter.add(userIds.get(i), prefixedGroupId);
                    insertedForGroup++;
                }

                url = getNextPageUrl(response);
            } finally {
                response.close();
            }
        }
        return insertedForGroup;
    }

    // used in InsertOktaGroups
    public List<Map> getAllGroups() throws Exception {
        CloseableHttpClient client = getSharedHttpClient(false);
        List<Map> allRecords = new ArrayList<>();

        String url = this.GETALLGROUPS;
        url = url.replace("<HOST>", hostName);

        while (url != null && !url.isEmpty()) {

            HttpGet httpGet = new HttpGet(url);
            String jsonResp = null;
            CloseableHttpResponse response = null;

            try {
                response = client.execute(httpGet);
                int statusCode = response.getStatusLine().getStatusCode();
                if (statusCode == 401) {
                    response.close();
                    client = getSharedHttpClient(true);
                    response = client.execute(httpGet);
                }

                if (response.getEntity() != null) {
                    jsonResp = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
                }
                ClientHandler.checkStatus(response, jsonResp);
                if (jsonResp == null || jsonResp.trim().isEmpty()) {
                    throw new IllegalStateException("Okta groups response was empty.");
                }
                JsonNode page = JSON.readTree(jsonResp);
                if (page == null || !page.isArray()) {
                    throw new IllegalStateException("Okta groups response was not a JSON array.");
                }

                List<Map> pageRecords = OktaParser.parseOktaGroup(jsonResp);
                if (page.size() != pageRecords.size()) {
                    throw new IllegalStateException("Okta groups response contained an invalid group record.");
                }
                if (pageRecords != null && !pageRecords.isEmpty()) {
                    allRecords.addAll(pageRecords);
                }

                url = getNextPageUrl(response);

            } catch (Exception e) {
                logger.error("Error during Okta groups pagination: " + e.getMessage(), e);
                throw e;
            } finally {
                if (response != null) {
                    response.close();
                }
            }
        }

        return allRecords;
    }

    // --- helper method ---
    private String getNextPageUrl(CloseableHttpResponse response) {
        Header[] linkHeaders = response.getHeaders("Link");
        if (linkHeaders == null || linkHeaders.length == 0) {
            linkHeaders = response.getHeaders("link");
        }

        if (linkHeaders != null) {
            for (Header header : linkHeaders) {
                String headerValue = header.getValue();
                if (headerValue != null && headerValue.contains("rel=\"next\"")) {
                    String[] parts = headerValue.split(",");
                    for (String part : parts) {
                        if (part.contains("rel=\"next\"")) {
                            int startIndex = part.indexOf('<');
                            int endIndex = part.indexOf('>');
                            if (startIndex != -1 && endIndex != -1) {
                                return part.substring(startIndex + 1, endIndex);
                            }
                        }
                    }
                }
            }
        }
        return null;
    }
    /*
    private List<Map> parseJson(String json) {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode bignode = null;
        List<Map> respList = new ArrayList();
        try {
            bignode = mapper.readTree(json);
        } catch (Exception e) {

        }
        if (bignode.isArray()) {
            for (JsonNode node : bignode) 
            {
                try {
                    Map<String, Object> map = mapper.readValue(node.toString(), HashMap.class);
                    logger.debug("id:" + map);
                    String id = (String) map.get("id");
                    String status = (String) map.get("status");
                    logger.debug("Profile:" + map.get("profile"));
                    Object o = map.get("profile");
                    if (o != null && o instanceof Map) {
                        Map tmpMap = (Map) o;
                        Map profMap = new HashMap();
                        profMap.put("id", id);
                        profMap.put("status", status);
                        profMap.put("userId", tmpMap.get("userId"));
                        profMap.put("edipiNum", tmpMap.get("edipiNum"));
                        profMap.put("email", tmpMap.get("email"));
                        //Map record = new HashMap();
                        //record.put(id, profMap);
                        respList.add(profMap);
                    }

                } catch (Exception e) {

                }
            }
        } 
        else 
        {
            try 
            {
                Map<String, Object> map = mapper.readValue(bignode.toString(), HashMap.class);
                String id = (String) map.get("id");
                String status = (String) map.get("status");
                logger.debug("Data:" + map);
                logger.debug("Profile:" + map.get("profile"));
                Object o = map.get("profile");
                if (o != null && o instanceof Map) {
                    Map tmpMap = (Map) o;
                    Map profMap = new HashMap();
                    profMap.put("id", id);
                    profMap.put("status", status);
                    profMap.put("userId", tmpMap.get("userId"));
                    profMap.put("edipiNum", tmpMap.get("edipiNum"));
                    profMap.put("email", tmpMap.get("email"));
                    //Map record = new HashMap();
                    //record.put(id, profMap);
                    respList.add(profMap);
                }

            } 
            catch (Exception e) 
            {

            }
        }
        return respList;
    }
     */

}
