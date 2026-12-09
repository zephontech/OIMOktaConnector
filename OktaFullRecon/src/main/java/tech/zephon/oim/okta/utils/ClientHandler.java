/*
 * To change this license header, choose License Headers in Project Properties.
 * To change this template file, choose Tools | Templates
 * and open the template in the editor.
 */
package tech.zephon.oim.okta.utils;

import com.thortech.util.logging.Logger;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import oracle.iam.application.vo.Attribute;
import oracle.iam.application.vo.BasicAttribute;
import org.apache.http.Header;
import org.apache.http.HttpEntity;
import org.apache.http.HttpResponse;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpDelete;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPatch;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.methods.HttpPut;
import org.apache.http.client.methods.HttpRequestBase;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.message.BasicHeader;
import org.apache.http.util.EntityUtils;
import org.identityconnectors.framework.common.exceptions.ConnectorException;

/**
 *
 * @author Frederick.Forester
 */
public class ClientHandler {

    public enum HttpOperation { GET, POST, DELETE, PATCH, PUT }
    
    private static Logger logger = Logger.getLogger(ClientHandler.class.getName());

    public String executeRequest(CloseableHttpClient httpClient, String url, HttpOperation operation, String json, HttpEntity entity) {
        HttpPut httpPut = null;
        logger.debug("executeRequest:" + operation);
        logger.debug("executeRequest:" + url);
        CloseableHttpResponse response = null;
        HttpRequestBase httpRequest = null;
        try {
            HttpGet httpGet = null;
            HttpPost httpPost = null;
            HttpDelete httpDelete = null;
            HttpPatch httpPatch = null;
            StringEntity stringEntity;
            String jsonResp = null;
            switch (operation) {
                case GET:
                    httpGet = new HttpGet(url);
                    break;
                case POST:
                    httpPost = new HttpPost(url);
                    if (entity != null) {
                        httpPost.setEntity(entity);
                        break;
                    }
                    stringEntity = new StringEntity(json, ContentType.APPLICATION_JSON);
                    logger.debug("post stringEntity:" + EntityUtils.toString(stringEntity));
                    break;
                case DELETE:
                    httpDelete = new HttpDelete(url);
                    break;
                case PATCH:
                    httpPatch = new HttpPatch(url);
                    stringEntity = new StringEntity(json, StandardCharsets.UTF_8);
                    httpPatch.setEntity((HttpEntity) stringEntity);
                    break;
                case PUT:
                    httpPut = new HttpPut(url);
                    stringEntity = new StringEntity(json, StandardCharsets.UTF_8);
                    httpPut.setEntity((HttpEntity) stringEntity);
                    break;
            }
            
            switch (operation) {
                case GET:
                    response = httpClient.execute((HttpUriRequest) httpGet);
                    break;
                case POST:
                    response = httpClient.execute((HttpUriRequest) httpPost);
                    break;
                case DELETE:
                    response = httpClient.execute((HttpUriRequest) httpDelete);
                    break;
                case PATCH:
                    response = httpClient.execute((HttpUriRequest) httpPatch);
                    break;
                case PUT:
                    response = httpClient.execute((HttpUriRequest) httpPut);
                    break;
            }
            
            Header[] headers = response.getAllHeaders();
            for (Header hdr : headers) {
                logger.debug("Hdr:" + hdr);
            }
            if (response.getEntity() != null) {
                jsonResp = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            }
            
            int rc = response.getStatusLine().getStatusCode();
            logger.debug("getStatusCode:" + rc);
            
            if (rc >= 200 && rc < 300)
            {
                return jsonResp;
            }
            else
            {
                logger.error("ERROR RESPONSE:" + rc);
                throw new IOException("ERROR Status:" + rc);
            }
        } catch (IOException e) {

            throw new ConnectorException("Error occurred while executing a " + operation + " REST call on the target.", e);
        } finally {
            if (httpPut != null) {
                httpPut.releaseConnection();
            }
            if (response != null) {
                try {
                    response.close();
                } catch (IOException e) {
                    throw new ConnectorException("Failed to close the resource CloseableResponse.", e);
                }
            }
        }
    }
    
    public CloseableHttpClient getHttpClient(Map<String, Object> authParams) {
        OktaOAuthAuthentication jwt = new OktaOAuthAuthentication();
        Map<String, String> aheaders = jwt.getAuthHeaders(authParams);
        logger.debug("Created Okta Authorization header.");
        HttpClientBuilder clientBuilder = HttpClients.custom();
        List<Header> headers = new ArrayList<Header>();
        for (String entry : aheaders.keySet()) {
            BasicHeader basicHeader = new BasicHeader(entry, aheaders.get(entry));
            headers.add(basicHeader);
        }
        clientBuilder.setDefaultHeaders(headers);
        CloseableHttpClient client = clientBuilder.build();
        return client;
    }
    
    public static Map<String, Object> createAuthParams(List<Attribute> advattrs,List<BasicAttribute> battrs)
    {
        Map<String, Object> authParams = new HashMap();
        String[] names = {"orgUrl", "clientId", "keyId", "keyStorePath", "keyAlias", "keyStorePassword", "scopes"};
        List<String> namesList = Arrays.asList(names);
        
        if (advattrs != null && !advattrs.isEmpty())
        {
            for(Attribute attr : advattrs)
            {
                String name = attr.getName();
                if (namesList.contains(name))
                {
                    authParams.put(attr.getName(), attr.getValue());
                    logger.debug("Loaded Okta authentication setting: " + name);
                }
                
            }
        }
        
        if (battrs != null && !battrs.isEmpty())
        {
            for(BasicAttribute attr : battrs)
            {
                if (namesList.contains(attr.getName())) {
                    authParams.put(attr.getName(), attr.getValue());
                    logger.debug("Loaded Okta authentication setting: " + attr.getName());
                }
            }
        }
        
        if (authParams.get("orgUrl") != null) {
            authParams.put("host", authParams.get("orgUrl"));
        }
        return authParams;
    }
    
    public static void checkStatus(HttpResponse response, String jsonResp) 
    {
        int statusCode = response.getStatusLine().getStatusCode();
        //log.info("REST call Status : " + response.getStatusLine(), new Object[0]);
        if (statusCode >= 200 && statusCode < 300) 
        {
          return;
        } 
        else 
        {
          try 
          {
            if (statusCode == 401)
            {
              throw new Exception("Unauthorized 401"); 
            }
            if (statusCode == 409)
            {
              throw new Exception("Unauthorized 409"); 
            }
            throw new ConnectorException("Invalid Status Error:" + statusCode);
          } 
          catch (Exception e) 
          {
            logger.error("Invalid Status Error Code:" + statusCode);
            logger.error("Invalid Status Error:" + e.getMessage());
            throw new ConnectorException((e));
          } 
        } 
    }
}
