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
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.http.Header;
import org.apache.http.HttpEntity;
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
public class OktaReconOperations {
    
    private Logger logger = Logger.getLogger(OktaReconOperations.class.getName());
    
    private String CHANGEDFILTER = "status eq \"ACTIVE\" and lastUpdated gt \"<DATESTRING>\"";
    private static String GETACTIVEUSERSCHANGED = "<HOST>/api/v1/users?filter=<CHANGED>";
    private String DEPROVISIONEDUSERS = "<HOST>/api/v1/users?filter=status%20eq%20%22DEPROVISIONED%22";
    private String GETACTIVEUSERS = "<HOST>/api/v1/users?filter=status%20eq%20%22ACTIVE%22";
    private String GETPROVISIONEDUSERS = "<HOST>/api/v1/users?filter=status%20eq%20%22PROVISIONED%22";
    
    private String[] reconAttributes = {"firstName","lastName","primaryPhone","title","login","userId","edipiNum","email"};
    
    private List<Map> allOktaUsers = new ArrayList();
    private Map<String, Object> authParams = new HashMap();
    private String hostName;

    public OktaReconOperations(Map<String, Object> authParams) {
        
        this.authParams.putAll(authParams);
        this.hostName = (String)this.authParams.get("host");
    }
    
    
    public void getAllActive(String dateString)
    {
        String filterUrl = this.makeFIlter(dateString);
        logger.info("Filter:" + filterUrl);
        this.getAllUsers(filterUrl);
    }
    
    public void getAllActive()
    {
        String url = this.GETACTIVEUSERS;
        url = url.replace("<HOST>", hostName);
        this.getAllUsers(url);
    }
    
    public void getAllProvisioned()
    {
        String url = this.GETPROVISIONEDUSERS;
        url = url.replace("<HOST>", hostName);
        this.getAllUsers(url);
    }
    
    public void getAllDeprovisioned()
    {
        String url = this.DEPROVISIONEDUSERS;
        url = url.replace("<HOST>", hostName);
        this.getAllUsers(url);
    }
    
    private void getAllUsers(String url) {
        ClientHandler handler = new ClientHandler();
        CloseableHttpClient client = handler.getHttpClient(this.authParams);
        String jsonMapString = "";
        Map respMap = getPagingRequest(client, url, ClientHandler.HttpOperation.GET, jsonMapString, null);
        String json = (String) respMap.get("json");
        String self = (String) respMap.get("self");
        String next = (String) respMap.get("next");
        logger.debug("next:" + next);
        logger.debug("Json:" + json);
        List<Map> records = OktaParser.parseOktaUser(json);
        allOktaUsers.addAll(records);
       
        while (next != null) {
            //client = this.getHttpClient();
            respMap = getPagingRequest(client, next, ClientHandler.HttpOperation.GET, jsonMapString, null);
            json = (String) respMap.get("json");
            self = (String) respMap.get("self");
            next = (String) respMap.get("next");
            logger.debug("next:" + next);
            logger.debug("Json next:" + json);
            records = OktaParser.parseOktaUser(json);
            allOktaUsers.addAll(records);
            //this.printLines(records);
        }

    }
    
    public Map getPagingRequest(CloseableHttpClient httpClient, String url, ClientHandler.HttpOperation operation, String json, HttpEntity entity) {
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
                logger.debug("Hdr:" + hdr);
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
            int rc = response.getStatusLine().getStatusCode();
            logger.debug("getStatusCode:" + rc);
            
            if (rc >= 200 && rc < 300)
            {
            }
            else
            {
                logger.error("ERROR:" + jsonResp );
                throw new IOException("ERROR Status:" + rc);
            }
            return respMap;
        } catch (Exception e) {
            e.printStackTrace();
        }
        return respMap;
    }
    
    @Deprecated
    private List<Map> parseJson(String json) {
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
                    String status = (String) map.get("status");
                    Object o = map.get("profile");
                    if (o != null && o instanceof Map) {
                        Map tmpMap = (Map) o;
                        Map profMap = new HashMap();
                        profMap.put("id", id);
                        profMap.put("status", status);
                        for(String attrName : this.reconAttributes)
                        {
                            profMap.put(attrName, tmpMap.get(attrName));
                        }
                        //profMap.put("userId", tmpMap.get("userId"));
                        //profMap.put("edipiNum", tmpMap.get("edipiNum"));
                        //profMap.put("email", tmpMap.get("email"));
                        //profMap.put("firstName", tmpMap.get("firstName"));
                        //profMap.put("lastName", tmpMap.get("lastName"));
                        //profMap.put("title", tmpMap.get("title"));
                        respList.add(profMap);
                    }

                } catch (Exception e) {

                }
            }
        } else {
            try {
                Map<String, Object> map = mapper.readValue(bignode.toString(), HashMap.class);
                String id = (String) map.get("id");
                String status = (String) map.get("status");
                Object o = map.get("profile");
                if (o != null && o instanceof Map) {
                    Map tmpMap = (Map) o;
                    Map profMap = new HashMap();
                    profMap.put("id", id);
                    profMap.put("status", status);
                    for(String attrName : this.reconAttributes)
                    {
                        profMap.put(attrName, tmpMap.get(attrName));
                    }
                    //profMap.put("userId", tmpMap.get("userId"));
                    //profMap.put("edipiNum", tmpMap.get("edipiNum"));
                    //profMap.put("email", tmpMap.get("email"));
                    //profMap.put("firstName", tmpMap.get("firstName"));
                    //profMap.put("lastName", tmpMap.get("lastName"));
                    //profMap.put("title", tmpMap.get("title"));
                    respList.add(profMap);
                }

            } catch (Exception e) {

            }
        }
        return respList;
    }
    
    public String makeFIlter(String dateString)
    {
        String filter = CHANGEDFILTER;
        filter = filter.replace("<DATESTRING>", dateString);
        filter = filter.replace("\"", "%22");
        filter = filter.replace(" ", "%20");
        String url = GETACTIVEUSERSCHANGED;
        url = url.replace("<CHANGED>", filter);
        url = url.replace("<HOST>", hostName);
        return url;
    }

    public void clearOktaUsers()
    {
        this.allOktaUsers.clear();
    }
    public List<Map> getOktaUsers() {
        return allOktaUsers;
    }

    public void setAuthParams(Map<String, Object> authParams) {
        this.authParams = authParams;
    }
    
    
}
