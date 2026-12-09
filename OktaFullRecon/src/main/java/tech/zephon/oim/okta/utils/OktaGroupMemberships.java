/*
 * To change this license header, choose License Headers in Project Properties.
 * To change this template file, choose Tools | Templates
 * and open the template in the editor.
 */
package tech.zephon.oim.okta.utils;

import java.nio.charset.StandardCharsets;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.thortech.util.logging.Logger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import oracle.iam.scheduler.vo.TaskSupport;
import org.apache.http.Header;
import org.apache.http.HttpResponse;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpRequestBase;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.util.EntityUtils;


/**
 *
 * @author Frederick.Forester
 */
public class OktaGroupMemberships {

    private Map<String, Object> authParams = new HashMap();
    //private List<Map> allOktaGroups = new ArrayList();
    private TreeMap userGroupMap = new TreeMap();
    private Logger logger = Logger.getLogger(OktaGroupMemberships.class.getName());
    
    private static String GETALLGROUPS = "https://dla-lg.okta.mil/api/v1/groups";
    private static String GETGROUPMEMBERS = "https://dla-lg.okta.mil/api/v1/groups/<GROUPID>/users";
    private ClientHandler handler;
    private TaskSupport parent;
    
    public OktaGroupMemberships(Map<String, Object> authParams) {
        this.authParams.putAll(authParams);
        handler = new ClientHandler();
    }

    public void setParent(TaskSupport parent) {
        this.parent = parent;
    }

    public TreeMap getUserGroupMap() {
        return userGroupMap;
    }
    
    public List<String> getUserGroups(String guid) {
        
        List<String> groups = (List)this.userGroupMap.get(guid);
        if (groups == null)
        {
            groups = new ArrayList();
        }
        return groups;
    }
    
    public void populate()
    {
        List<Map> allOktaGroups = this.getAllGroups(GETALLGROUPS);
        Map groupMap = this.createGroupMap(allOktaGroups);
        logger.debug("Total Groups:" + groupMap.size());
        this.buildUserGroupMap(groupMap);
        logger.debug("populated:" + this.userGroupMap.size());
    }
    
    
    /*
    put all the groups in a map
    */
    private Map createGroupMap(List<Map> allOktaGroups)
    {
        logger.debug("Data:" + allOktaGroups.size());
        Map groupMap = new HashMap();
        for(Map record : allOktaGroups)
        {
           String guid = (String)record.get("id");
           String name = (String)record.get("name");
           groupMap.put(guid,name);
        }
        return groupMap;
    }
    
    /*
    create a map of users and thier groups
    */
    private void buildUserGroupMap(Map groupMap)
    {
        Set<String> keys = groupMap.keySet();
        for(String key : keys)
        {
            if (this.parent.isStop())
            {
                break;
            }
            logger.debug("");
            logger.debug("Get users:" + key + ":" + groupMap.get(key));
            String url = OktaGroupMemberships.GETGROUPMEMBERS;
            url = url.replace("<GROUPID>", key);
            List<String> members = this.getAllMembers(url);
            
            for(String guid : members)
            {
                List<String> userGroups = (List)this.userGroupMap.get(guid);
                if (userGroups == null)
                {
                    userGroups = new ArrayList();
                }
                userGroups.add(key);
                logger.debug("Adding group to user:" + guid + ":" + key);
                
                this.userGroupMap.put(guid, userGroups);
            }
            
            logger.debug("Users:" + members);
            logger.debug("");
        }
        
    }
    
    private List<String> getAllMembers(String url) {
        CloseableHttpClient client = this.getHttpClient();
        String jsonMapString = "";
        List<String> response = new ArrayList();
        Map respMap = getPagingRequest(client, url);
        String json = (String) respMap.get("json");
        String self = (String) respMap.get("self");
        String next = (String) respMap.get("next");
        List<String> records = parseJsonMembers(json);
        response.addAll(records);
       
        while (next != null) {
            respMap = getPagingRequest(client, next);
            json = (String) respMap.get("json");
            self = (String) respMap.get("self");
            next = (String) respMap.get("next");
            records = parseJsonMembers(json);
            response.addAll(records);
        }
        return response;
    }
    
    private List<Map> getAllGroups(String url)
    {
        List<Map> allOktaGroups = new ArrayList();
        CloseableHttpClient client = this.getHttpClient();
        String jsonMapString = "";
        Map respMap = getPagingRequest(client, url);
        String json = (String) respMap.get("json");
        String self = (String) respMap.get("self");
        String next = (String) respMap.get("next");
        List<Map> records = parseJsonGroup(json);
        allOktaGroups.addAll(records);
       
        while (next != null) {
            respMap = getPagingRequest(client, next);
            json = (String) respMap.get("json");
            self = (String) respMap.get("self");
            next = (String) respMap.get("next");
            records = parseJsonGroup(json);
            allOktaGroups.addAll(records);
        }
        return allOktaGroups;
    }
    
    private CloseableHttpClient getHttpClient() {
        return this.handler.getHttpClient(this.authParams);
        /*
        OktaOAuthAuthentication jwt = new OktaOAuthAuthentication();
        Map<String, String> aheaders = jwt.getAuthHeaders(this.authParams);
        HttpClientBuilder clientBuilder = HttpClients.custom();
        List<Header> headers = new ArrayList<Header>();
        for (String entry : aheaders.keySet()) {
            BasicHeader basicHeader = new BasicHeader(entry, aheaders.get(entry));
            headers.add(basicHeader);
        }
        clientBuilder.setDefaultHeaders(headers);
        CloseableHttpClient client = clientBuilder.build();
        return client;
        */
    }
    
    private List<Map> parseJsonGroup(String json) {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode bignode = null;
        List<Map> respList = new ArrayList();
        try {
            bignode = mapper.readTree(json);
        } catch (Exception e) {

        }
        if (bignode.isArray()) {
            for (JsonNode node : bignode) {
                try {
                    Map<String, Object> map = mapper.readValue(node.toString(), HashMap.class);
                    String id = (String) map.get("id");
                    Object o = map.get("profile");
                    if (o != null && o instanceof Map) {
                        Map tmpMap = (Map) o;
                        Map profMap = new HashMap();
                        profMap.put("id", id);
                        profMap.put("name", tmpMap.get("name"));
                        respList.add(profMap);
                    }

                } catch (Exception e) {

                }
            }
        } else {
            try {
                Map<String, Object> map = mapper.readValue(bignode.toString(), HashMap.class);
                String id = (String) map.get("id");
                Object o = map.get("profile");
                if (o != null && o instanceof Map) {
                    Map tmpMap = (Map) o;
                    Map profMap = new HashMap();
                    profMap.put("id", id);
                    profMap.put("name", tmpMap.get("name"));
                    respList.add(profMap);
                }

            } catch (Exception e) {

            }
        }
        return respList;
    }
    
    private List<String> parseJsonMembers(String json) {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode bignode = null;
        List<String> respList = new ArrayList();
        
        try {
            bignode = mapper.readTree(json);
        } catch (Exception e) {

        }
        if (bignode.isArray()) {
            for (JsonNode node : bignode) {
                try {
                    Map profMap = new HashMap();
                    Map<String, Object> map = mapper.readValue(node.toString(), HashMap.class);
                    String id = (String) map.get("id");
                    Object o = map.get("profile");
                    if (o != null && o instanceof Map) {
                        Map tmpMap = (Map) o;
                        
                        profMap.put("userId", tmpMap.get("userId"));
                        profMap.put("edipiNum", tmpMap.get("edipiNum"));
                        profMap.put("email", tmpMap.get("email"));
                        
                    }
                    o = map.get("_links");
                    if (o != null && o instanceof Map)
                    {
                        logger.debug("_LINKS:" + o);
                        Map m = (Map)o;
                        Object obj = m.get("self");
                        logger.debug("self:" + obj);
                        if (obj instanceof Map)
                        {
                            String link = (String)((Map)obj).get("href");
                            if (link != null)
                            {
                                int pos = link.lastIndexOf("/");
                                pos++;
                                String guid = link.substring(pos);
                                respList.add(guid);
                                profMap.put("id",guid);
                                logger.debug("PLINK:" + link);
                            }
                        }
                    }
                } catch (Exception e) {

                }
            }
        } else {
            try {
                Map profMap = new HashMap();
                Map<String, Object> map = mapper.readValue(bignode.toString(), HashMap.class);
                String id = (String) map.get("id");
                Object o = map.get("profile");
                if (o != null && o instanceof Map) {
                    Map tmpMap = (Map) o;
                    
                    profMap.put("userId", tmpMap.get("userId"));
                    profMap.put("edipiNum", tmpMap.get("edipiNum"));
                    profMap.put("email", tmpMap.get("email"));
                    
                }
                o = map.get("_links");
                if (o != null && o instanceof Map)
                {
                    logger.debug("_LINKS:" + o);
                    Map m = (Map)o;
                    Object obj = m.get("self");
                    logger.debug("self:" + obj);
                    if (obj instanceof Map)
                    {
                        String link = (String)((Map)obj).get("href");
                        if (link != null)
                        {
                            int pos = link.lastIndexOf("/");
                            pos++;
                            String guid = link.substring(pos);
                            profMap.put("id",guid);
                            respList.add(guid);
                            logger.debug("PLINK:" + link);
                        }
                    }
                }
            } catch (Exception e) {

            }
        }
        return respList;
    }
    
    private Map getPagingRequest(CloseableHttpClient httpClient, String url) {
        CloseableHttpResponse response = null;
        HttpRequestBase httpRequest = null;
        String jsonResp = null;
        HttpGet httpGet = null;
        Map respMap = new HashMap();
        try {
            httpGet = new HttpGet(url);
            response = httpClient.execute((HttpUriRequest) httpGet);
            Header[] headers = response.getAllHeaders();
            for (Header hdr : headers) {
                if (hdr.getName().equals("link")) {
                    if (hdr.getValue().contains("self")) {
                        respMap.put("self", hdr.getValue());
                    }
                    if (hdr.getValue().contains("next")) {
                        String nxt = hdr.getValue();
                        int pos = nxt.indexOf("; rel=");
                        nxt = nxt.substring(1,pos-1);
                        respMap.put("next", nxt);
                    }
                }

            }
            if (response.getEntity() != null) {
                jsonResp = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
                respMap.put("json", jsonResp);
            }
            ClientHandler.checkStatus((HttpResponse) response, jsonResp);
            return respMap;
        } catch (Exception e) {
            logger.error("Error paging:" + e.getMessage(),e);
        }
        return respMap;
    }

    
}
