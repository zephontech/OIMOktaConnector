/*
 * To change this license header, choose License Headers in Project Properties.
 * To change this template file, choose Tools | Templates
 * and open the template in the editor.
 */
package tech.zephon.oim.okta.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.thortech.util.logging.Logger;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 *
 * @author Frederick.Forester
 */
public class OktaParser {

    private static Logger logger = Logger.getLogger(OktaParser.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    // UPDATED: Added all the missing attributes that Recon tasks expect
    private static String[] userAttributes = {
        "firstName", "lastName", "primaryPhone", "title", "login", "userId", "edipiNum", "email",
        "location", "middleName", "organization", "manager", "rabbitcompany", "department"
    };

    private static String[] groupAttributes = {"name", "description"};

    /**
     * Lightweight parser that extracts only the user "id" field from a JSON array
     * of Okta users (e.g. /api/v1/groups/{id}/users?limit=1000) without re-serializing
     * each JsonNode or allocating intermediate HashMaps.
     */
    public static List<String> parseOktaUserIds(String json) throws IOException {
        List<String> userIds = new ArrayList<>();
        if (json == null || json.isEmpty()) {
            throw new IOException("Okta group-members response was empty.");
        }
        JsonNode page = MAPPER.readTree(json);
        if (page == null || !page.isArray()) {
            throw new IOException("Okta group-members response was not a JSON array.");
        }
        for (JsonNode user : page) {
            JsonNode idNode = user.get("id");
            if (idNode == null || idNode.isNull() || idNode.asText().trim().isEmpty()) {
                throw new IOException("Okta group-members response contained a user without an id.");
            }
            userIds.add(idNode.asText());
        }
        return userIds;
    }

    public static List<Map> parseOktaUser(String json) {
        JsonNode bignode = null;
        List<Map> respList = new ArrayList();

        try {
            bignode = MAPPER.readTree(json);
        } catch (Exception e) {
        }
        if (bignode == null) {
            return respList;
        }

        if (bignode.isArray()) {
            for (JsonNode node : bignode) {
                try {
                    Map<String, Object> map = MAPPER.readValue(node.toString(), HashMap.class);
                    // logger.debug("id:" + map);
                    String id = (String) map.get("id");
                    String status = (String) map.get("status");
                    String last = (String) map.get("lastUpdated");
                    // logger.debug("Profile:" + map.get("profile"));
                    Object o = map.get("profile");

                    if (o != null && o instanceof Map) {
                        Map tmpMap = (Map) o;
                        Map profMap = new HashMap();
                        profMap.put("id", id);
                        profMap.put("status", status);
                        profMap.put("lastUpdated", last);

                        // UPDATED: Null-safe attribute mapping
                        for (String attrName : userAttributes) {
                            Object value = tmpMap.get(attrName);
                            profMap.put(attrName, (value == null) ? "" : value);
                        }
                        respList.add(profMap);
                    }
                } catch (Exception e) {
                }
            }
        } else {
            try {
                Map<String, Object> map = MAPPER.readValue(bignode.toString(), HashMap.class);
                String id = (String) map.get("id");
                String status = (String) map.get("status");
                String last = (String) map.get("lastUpdated");
                // logger.debug("Profile:" + map.get("profile"));
                Object o = map.get("profile");

                if (o != null && o instanceof Map) {
                    Map tmpMap = (Map) o;
                    Map profMap = new HashMap();
                    profMap.put("id", id);
                    profMap.put("status", status);
                    profMap.put("lastUpdated", last);

                    // UPDATED: Null-safe attribute mapping
                    for (String attrName : userAttributes) {
                        Object value = tmpMap.get(attrName);
                        profMap.put(attrName, (value == null) ? "" : value);
                    }
                    respList.add(profMap);
                }
            } catch (Exception e) {
            }
        }
        return respList;
    }

    public static List<Map> parseOktaUserGroup(String json) {
        JsonNode bignode = null;
        List<Map> respList = new ArrayList();

        try {
            bignode = MAPPER.readTree(json);
        } catch (Exception e) {
        }
        if (bignode == null) {
            return respList;
        }

        if (bignode.isArray()) {
            for (JsonNode node : bignode) {
                try {
                    JsonNode idNode = node.get("id");
                    JsonNode profileNode = node.get("profile");
                    if (idNode != null && profileNode != null && profileNode.isObject()) {
                        Map profMap = new HashMap();
                        profMap.put("id", idNode.asText());
                        for (String attrName : groupAttributes) {
                            JsonNode valNode = profileNode.get(attrName);
                            profMap.put(attrName, (valNode == null || valNode.isNull()) ? "" : valNode.asText());
                        }
                        respList.add(profMap);
                    }
                } catch (Exception e) {
                }
            }
        } else {
            try {
                JsonNode idNode = bignode.get("id");
                JsonNode profileNode = bignode.get("profile");
                if (idNode != null && profileNode != null && profileNode.isObject()) {
                    Map profMap = new HashMap();
                    profMap.put("id", idNode.asText());
                    for (String attrName : groupAttributes) {
                        JsonNode valNode = profileNode.get(attrName);
                        profMap.put(attrName, (valNode == null || valNode.isNull()) ? "" : valNode.asText());
                    }
                    respList.add(profMap);
                }
            } catch (Exception e) {
            }
        }
        return respList;
    }

    public static List<Map> parseOktaGroup(String json) {
        JsonNode bignode = null;
        List<Map> respList = new ArrayList();

        try {
            bignode = MAPPER.readTree(json);
        } catch (Exception e) {
        }
        if (bignode == null) {
            return respList;
        }

        if (bignode.isArray()) {
            for (JsonNode node : bignode) {
                try {
                    JsonNode idNode = node.get("id");
                    JsonNode profileNode = node.get("profile");
                    if (idNode != null && profileNode != null && profileNode.isObject()) {
                        Map profMap = new HashMap();
                        profMap.put("id", idNode.asText());
                        JsonNode nameNode = profileNode.get("name");
                        profMap.put("name", (nameNode == null || nameNode.isNull()) ? "" : nameNode.asText());
                        respList.add(profMap);
                    }
                } catch (Exception e) {
                }
            }
        } else {
            try {
                JsonNode idNode = bignode.get("id");
                JsonNode profileNode = bignode.get("profile");
                if (idNode != null && profileNode != null && profileNode.isObject()) {
                    Map profMap = new HashMap();
                    profMap.put("id", idNode.asText());
                    JsonNode nameNode = profileNode.get("name");
                    profMap.put("name", (nameNode == null || nameNode.isNull()) ? "" : nameNode.asText());
                    respList.add(profMap);
                }
            } catch (Exception e) {
            }
        }
        return respList;
    }
}
