/*
 * To change this license header, choose License Headers in Project Properties.
 * To change this template file, choose Tools | Templates
 * and open the template in the editor.
 */
package tech.zephon.oim.okta.utils;

import com.thortech.util.logging.Logger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;

/**
 *
 * @author Frederick.Forester
 */
public class OIMSql {

    public static final String INSERTOKTAGROUP = "INSERT INTO OKTA_USER_GROUPS (USER_GUID, GROUP_GUID) VALUES (?, ?)";
    public static final String TRUNCATEOKTAGROUPS = "TRUNCATE TABLE OKTA_USER_GROUPS";
    // new 2616
    public static final String GETOKTAGROUPSFORUSER = "SELECT GROUP_GUID FROM OKTA_USER_GROUPS WHERE USER_GUID = ?";
    public static final String GETALLOKTAGROUPS = "SELECT USER_GUID, GROUP_GUID FROM OKTA_USER_GROUPS WHERE GROUP_GUID LIKE ?";

    public static String GETPROVISIONINGACCOUNTS
            = "select "
            + "usr.usr_key,oiu.orc_key "
            + "from oiu,usr,ud_okta "
            + "where oiu.usr_key = usr.usr_key "
            + "and oiu.orc_key = ud_okta.orc_key "
            + "and usr.usr_status = 'Active' "
            + "and usr.usr_key = ? "
            + "and oiu.ost_key = (select ost_key from ost where obj_key=? and ost_status='Provisioning')";

    public static String GETUSRKEY = "select usr_key from usr where usr_login = ?";
    public static String GETUSRSTATUS = "select usr_status from usr where usr_login = ?";
    public static String GETACTIVEUSRKEY = "select usr_key from usr where usr_status != 'Deleted' and usr_login = ?";

    public static String GETAPPINSTANCE = "select app_instance_key,object_key,svr_name "
            + " from "
            + "app_instance ai,svr,obj "
            + "where "
            + "ai.app_instance_name = ? "
            + "and ai.OBJECT_KEY = obj.OBJ_KEY "
            + "and ai.itresource_key = svr.SVR_KEY";

    public static final String UPDATEORC = "update orc set orc_status='X' where orc_key=?";

    public static final String UPDATEOIU = "UPDATE OIU  "
            + "SET OST_key=(Select ost_key from ost where obj_key=? and OST_status='Revoked') "
            + "WHERE OST_key=(Select ost_key from ost where obj_key=? and OST_status='Provisioning') AND orc_key=?";

    public static final String UPDATESCH = "update sch set sch_status='X' where sch_key in(select sch_key from osi where orc_key=?)";

    public static String GETALLACTIVEACCOUNTS
            = "select "
            + "usr.usr_key,ud_okta.orc_key,ud_okta_object_id,ud_okta_user_id,ud_okta_email,ud_okta_edipi "
            + "from oiu,ost,usr,ud_okta  "
            + "where oiu.usr_key = usr.usr_key  "
            + "and oiu.orc_key = ud_okta.orc_key  "
            + "and oiu.ost_key = ost.ost_key "
            + "and usr.usr_status = 'Active'  "
            + "and ud_okta.ud_okta_object_id is not null "
            + "and oiu.ost_key in (select ost_key from ost where obj_key=? and ost_status in ('Provisioned','Enabled','Disabled')) ";

    private static final String GETACTIVEACCOUNTSFORUSER
            = "select "
            + "usr.usr_key,oiu.orc_key,ost.ost_status "
            + "from oiu,ost,usr,%s acct,obj "
            + "where oiu.usr_key = usr.usr_key  "
            + "and oiu.orc_key = acct.orc_key  "
            + "and oiu.ost_key = ost.ost_key "
            + "and ost.obj_key = obj.obj_key "
            + "and usr.usr_status = 'Active'  "
            + "and usr.usr_key = ? "
            + "and obj.obj_key=? "
            + "and acct.%s = ?";

    public static String GETALLACCOUNTS
            = "select "
            + "usr.usr_key,ud_okta.orc_key,ud_okta_object_id,ud_okta_user_id,ud_okta_email,ud_okta_edipi "
            + "from oiu,ost,usr,ud_okta  "
            + "where oiu.usr_key = usr.usr_key  "
            + "and oiu.orc_key = ud_okta.orc_key  "
            + "and oiu.ost_key = ost.ost_key "
            + "and usr.usr_status in ('Active','Disabled')  "
            + "and ud_okta.ud_okta_object_id is not null "
            + "and oiu.ost_key in (select ost_key from ost where obj_key=? and ost_status in ('Provisioned','Enabled','Disabled')) ";

    public static final String REVOKEACTIVE = "UPDATE OIU  "
            + "SET OST_key=(Select ost_key from ost where obj_key=? and OST_status='Revoked') "
            + "WHERE OST_key=(Select ost_key from ost where obj_key=? and OST_status = ?) AND orc_key=?";

    private Logger logger = Logger.getLogger(OIMSql.class.getName());
    private DataSource oimDataSource;

    public OIMSql(DataSource oimDataSource) {
        this.oimDataSource = oimDataSource;
    }

    // new 2616
    public List<String> getOktaGroupsForUser(String userGuid) throws Exception {
        Connection oimConnection = null;
        PreparedStatement prepStatement = null;
        ResultSet rs = null;
        List<String> groups = new ArrayList<>();

        try {
            oimConnection = this.oimDataSource.getConnection();
            prepStatement = oimConnection.prepareStatement(OIMSql.GETOKTAGROUPSFORUSER);
            prepStatement.setString(1, userGuid);
            rs = prepStatement.executeQuery();

            while (rs.next()) {
                groups.add(rs.getString("GROUP_GUID"));
            }
            return groups;
        } catch (Exception e) {
            logger.error("SQL Error getting groups for user " + userGuid + ": " + e.getMessage(), e);
            throw e;
        } finally {
            if (rs != null) {
                rs.close();
            }
            if (prepStatement != null) {
                prepStatement.close();
            }
            if (oimConnection != null) {
                oimConnection.close();
            }
        }
    }

    /**
     * Preloads all rows from OKTA_USER_GROUPS in a single streaming query
     * (fetchSize=10000) and deduplicates GROUP_GUID strings in memory.
     */
    public Map<String, List<String>> loadAllOktaGroupsByUser(long itResourceKey) throws Exception {
        Connection oimConnection = null;
        PreparedStatement prepStatement = null;
        ResultSet rs = null;
        Map<String, List<String>> userGroupsMap = new HashMap<>(350000);
        Map<String, String> canonicalGroupIds = new HashMap<>(2048);
        long startMs = System.currentTimeMillis();
        long rowCount = 0L;

        try {
            oimConnection = this.oimDataSource.getConnection();
            prepStatement = oimConnection.prepareStatement(OIMSql.GETALLOKTAGROUPS);
            prepStatement.setString(1, itResourceKey + "~%");
            prepStatement.setFetchSize(10000);
            rs = prepStatement.executeQuery();

            while (rs.next()) {
                String userGuid = rs.getString(1);
                String groupGuid = rs.getString(2);
                if (userGuid == null || groupGuid == null) {
                    continue;
                }
                String canonicalGroup = canonicalGroupIds.get(groupGuid);
                if (canonicalGroup == null) {
                    canonicalGroup = groupGuid;
                    canonicalGroupIds.put(canonicalGroup, canonicalGroup);
                }
                List<String> groups = userGroupsMap.get(userGuid);
                if (groups == null) {
                    groups = new ArrayList<>(8);
                    userGroupsMap.put(userGuid, groups);
                }
                groups.add(canonicalGroup);
                rowCount++;
            }
            long elapsedMs = System.currentTimeMillis() - startMs;
            logger.info("Preloaded " + rowCount + " Okta group memberships for "
                    + userGroupsMap.size() + " distinct users (" + canonicalGroupIds.size()
                    + " distinct groups) in " + elapsedMs + " ms.");
            return userGroupsMap;
        } catch (Exception e) {
            logger.error("SQL Error preloading OKTA_USER_GROUPS: " + e.getMessage(), e);
            throw e;
        } finally {
            if (rs != null) {
                rs.close();
            }
            if (prepStatement != null) {
                prepStatement.close();
            }
            if (oimConnection != null) {
                oimConnection.close();
            }
        }
    }

    public BatchGroupInserter createBatchGroupInserter(int batchSize, int commitEvery) throws Exception {
        return new BatchGroupInserter(this.oimDataSource, batchSize, commitEvery, this.logger);
    }

    public static class BatchGroupInserter implements AutoCloseable {
        private final Connection connection;
        private final PreparedStatement prepStatement;
        private final int batchSize;
        private final int commitEvery;
        private final Logger logger;
        private int pendingInBatch = 0;
        private int uncommittedCount = 0;
        private long totalInserted = 0L;

        public BatchGroupInserter(DataSource dataSource, int batchSize, int commitEvery, Logger logger) throws Exception {
            this.batchSize = batchSize > 0 ? batchSize : 5000;
            this.commitEvery = commitEvery > 0 ? commitEvery : 50000;
            this.logger = logger;
            this.connection = dataSource.getConnection();
            this.connection.setAutoCommit(false);
            this.prepStatement = this.connection.prepareStatement(OIMSql.INSERTOKTAGROUP);
        }

        public void add(String userGuid, String prefixedGroupGuid) throws Exception {
            this.prepStatement.setString(1, userGuid);
            this.prepStatement.setString(2, prefixedGroupGuid);
            this.prepStatement.addBatch();
            this.pendingInBatch++;
            this.uncommittedCount++;
            this.totalInserted++;

            if (this.pendingInBatch >= this.batchSize) {
                this.prepStatement.executeBatch();
                this.pendingInBatch = 0;
            }
            if (this.uncommittedCount >= this.commitEvery) {
                if (this.pendingInBatch > 0) {
                    this.prepStatement.executeBatch();
                    this.pendingInBatch = 0;
                }
                this.connection.commit();
                this.uncommittedCount = 0;
            }
        }

        public void flushAndCommit() throws Exception {
            if (this.pendingInBatch > 0) {
                this.prepStatement.executeBatch();
                this.pendingInBatch = 0;
            }
            if (this.uncommittedCount > 0) {
                this.connection.commit();
                this.uncommittedCount = 0;
            }
        }

        public long getTotalInserted() {
            return this.totalInserted;
        }

        @Override
        public void close() {
            try {
                flushAndCommit();
            } catch (Exception e) {
                logger.error("Error flushing final batch in BatchGroupInserter: " + e.getMessage(), e);
            }
            try {
                if (this.prepStatement != null) {
                    this.prepStatement.close();
                }
            } catch (Exception ignored) {
            }
            try {
                if (this.connection != null) {
                    try {
                        this.connection.setAutoCommit(true);
                    } catch (Exception ignored) {
                    }
                    this.connection.close();
                }
            } catch (Exception ignored) {
            }
        }
    }

    public void insertOktaGroup(String uid, String guid) throws Exception {
        Connection oimConnection = null;
        PreparedStatement prepStatement = null;
        try {
            oimConnection = this.oimDataSource.getConnection();
            prepStatement = oimConnection.prepareStatement(OIMSql.INSERTOKTAGROUP);
            prepStatement.setString(1, uid);
            prepStatement.setString(2, guid);
            prepStatement.executeUpdate();
        } catch (Exception e) {
            logger.error("SQL error during INSERT: " + e.getMessage(), e);
            throw e;
        } finally {
            if (prepStatement != null) {
                prepStatement.close();
            }
            if (oimConnection != null) {
                oimConnection.close();
            }
        }
    }

    public void truncateOktaGroups() throws Exception {
        Connection oimConnection = null;
        Statement statement = null;
        try {
            oimConnection = this.oimDataSource.getConnection();
            statement = oimConnection.createStatement();
            logger.info("Truncating OKTA_USER_GROUPS table...");
            statement.execute(OIMSql.TRUNCATEOKTAGROUPS);
        } catch (Exception e) {
            logger.error("SQL error during TRUNCATE: " + e.getMessage(), e);
            throw e;
        } finally {
            if (statement != null) {
                statement.close();
            }
            if (oimConnection != null) {
                oimConnection.close();
            }
        }
    }

    public List<Map> getAllAccounts(Long objKey) throws Exception {
        Connection oimConnection = null;
        PreparedStatement prepStatement = null;
        ResultSet rs = null;
        List<Map> orcKeys = new ArrayList();

        try {
            oimConnection = this.oimDataSource.getConnection();
            prepStatement = oimConnection.prepareStatement(OIMSql.GETALLACCOUNTS);
            prepStatement.setLong(1, objKey);
            rs = prepStatement.executeQuery();
            Long orckey = null;
            while (rs.next()) {

                orckey = rs.getLong("orc_key");
                if (orckey == null || orckey == 0L) {
                    continue;
                }
                String guid = rs.getString("ud_okta_object_id");
                String userId = rs.getString("ud_okta_user_id");
                String email = rs.getString("ud_okta_email");
                String edipi = rs.getString("ud_okta_edipi");
                //if (guid == null || guid.trim().isEmpty())
                //{
                //    continue;
                //}
                Map map = new HashMap();
                map.put("ORC_KEY", orckey);
                map.put("GUID", guid);
                map.put("USERID", userId);
                map.put("EMAIL", email);
                map.put("EDIPI", edipi);
                orcKeys.add(map);
            }
        } catch (Exception e) {
            logger.error("Error in validate userLogin Name:" + e.getMessage(), e);
            throw e;
        } finally {
            if (rs != null) {
                rs.close();
            }
            if (prepStatement != null) {
                prepStatement.close();
            }
            if (oimConnection != null) {
                oimConnection.close();
            }
        }
        return orcKeys;
    }

    public List<Map> getAllActiveAccounts(Long objKey) throws Exception {
        Connection oimConnection = null;
        PreparedStatement prepStatement = null;
        ResultSet rs = null;
        List<Map> orcKeys = new ArrayList();

        try {
            oimConnection = this.oimDataSource.getConnection();
            prepStatement = oimConnection.prepareStatement(OIMSql.GETALLACTIVEACCOUNTS);
            prepStatement.setLong(1, objKey);
            rs = prepStatement.executeQuery();
            Long orckey = null;
            while (rs.next()) {

                orckey = rs.getLong("orc_key");
                if (orckey == null || orckey == 0L) {
                    continue;
                }
                String guid = rs.getString("ud_okta_object_id");
                if (guid == null || guid.trim().isEmpty()) {
                    continue;
                }
                Map map = new HashMap();
                map.put("ORC_KEY", orckey);
                map.put("GUID", guid);
                orcKeys.add(map);
            }
        } catch (Exception e) {
            logger.error("Error in validate userLogin Name:" + e.getMessage(), e);
            throw e;
        } finally {
            if (rs != null) {
                rs.close();
            }
            if (prepStatement != null) {
                prepStatement.close();
            }
            if (oimConnection != null) {
                oimConnection.close();
            }
        }
        return orcKeys;
    }

    public void validateAccountForm(String table, String guidColumn) throws Exception {
        String sql = "select orc_key, " + sqlIdentifier(guidColumn) + " from " + sqlIdentifier(table) + " where 1 = 0";
        try (Connection connection = oimDataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.executeQuery().close();
        }
    }

    private static String sqlIdentifier(String identifier) {
        if (identifier == null || !identifier.matches("[A-Za-z][A-Za-z0-9_]{0,127}")) {
            throw new IllegalArgumentException("Invalid generated OIG form table or column identifier");
        }
        return identifier;
    }

    public List<Map> getActiveAccountsForUser(Long usrKey, Long objKey, String oktaGuid,
            String table, String guidColumn) throws Exception {
        String sql = String.format(GETACTIVEACCOUNTSFORUSER, sqlIdentifier(table), sqlIdentifier(guidColumn));
        Connection oimConnection = null;
        PreparedStatement prepStatement = null;
        ResultSet rs = null;
        List<Map> orcKeys = new ArrayList();

        try {
            oimConnection = this.oimDataSource.getConnection();
            prepStatement = oimConnection.prepareStatement(sql);
            prepStatement.setLong(1, usrKey);
            prepStatement.setLong(2, objKey);
            prepStatement.setString(3, oktaGuid);
            rs = prepStatement.executeQuery();
            Long orckey = null;
            while (rs.next()) {
                String ostStatus = rs.getString("ost_status");
                if ("Revoked".equals(ostStatus)) {
                    continue;
                }
                orckey = rs.getLong("orc_key");
                if (orckey == null || orckey == 0L) {
                    continue;
                }
                String status = rs.getString("ost_status");
                if (status == null || status.trim().isEmpty()) {
                    continue;
                }
                Map map = new HashMap();
                map.put("ORC_KEY", orckey);
                map.put("OST_STATUS", status);
                orcKeys.add(map);
            }
        } catch (Exception e) {
            logger.error("Error in validate userLogin Name:" + e.getMessage(), e);
            throw e;
        } finally {
            if (rs != null) {
                rs.close();
            }
            if (prepStatement != null) {
                prepStatement.close();
            }
            if (oimConnection != null) {
                oimConnection.close();
            }
        }
        return orcKeys;
    }

    public void revokeActiveAccount(Long orcKey, Long objKey, String status) throws Exception {
        Connection oimConnection = null;
        PreparedStatement ps = null;

        try {
            oimConnection = this.oimDataSource.getConnection();
            ps = oimConnection.prepareStatement(OIMSql.REVOKEACTIVE);
            ps.setLong(1, objKey);
            ps.setLong(2, objKey);
            ps.setString(3, status);
            ps.setLong(4, orcKey);
            int rc = ps.executeUpdate();
        } catch (Exception e) {
            logger.error("SQLERROR:" + e.getMessage(), e);
            throw e;
        } finally {
            if (ps != null) {
                ps.close();
            }
            if (oimConnection != null) {
                oimConnection.close();
            }
        }
    }

    public Long getUserKey(String userLogin) throws Exception {
        Connection oimConnection = null;
        PreparedStatement prepStatement = null;
        ResultSet rs = null;

        try {
            oimConnection = this.oimDataSource.getConnection();
            prepStatement = oimConnection.prepareStatement(OIMSql.GETUSRKEY);
            prepStatement.setString(1, userLogin);
            rs = prepStatement.executeQuery();
            Long key = null;
            while (rs.next()) {
                key = rs.getLong("usr_key");
            }
            if (key == null || key == 0L) {
                throw new Exception("Invalid userLogin Name:" + userLogin);
            }
            return Long.valueOf(key);
        } catch (Exception e) {
            logger.error("Error in validate userLogin Name:" + e.getMessage(), e);
            throw e;
        } finally {
            if (rs != null) {
                rs.close();
            }
            if (prepStatement != null) {
                prepStatement.close();
            }
            if (oimConnection != null) {
                oimConnection.close();
            }
        }
    }

    public String getUserStatus(String userLogin) throws Exception {
        Connection oimConnection = null;
        PreparedStatement prepStatement = null;
        ResultSet rs = null;

        try {
            oimConnection = this.oimDataSource.getConnection();
            prepStatement = oimConnection.prepareStatement(OIMSql.GETUSRSTATUS);
            prepStatement.setString(1, userLogin);
            rs = prepStatement.executeQuery();
            String status = null;
            while (rs.next()) {
                status = rs.getString("usr_status");
            }
            if (status == null || status.trim().isEmpty()) {
                return null;
            }
            return status;
        } catch (Exception e) {
            logger.error("Error in validate userLogin Name:" + e.getMessage(), e);
            throw e;
        } finally {
            if (rs != null) {
                rs.close();
            }
            if (prepStatement != null) {
                prepStatement.close();
            }
            if (oimConnection != null) {
                oimConnection.close();
            }
        }
    }

    public Long getActiveUserKey(String userLogin) throws Exception {
        Connection oimConnection = null;
        PreparedStatement prepStatement = null;
        ResultSet rs = null;

        try {
            oimConnection = this.oimDataSource.getConnection();
            prepStatement = oimConnection.prepareStatement(OIMSql.GETACTIVEUSRKEY);
            prepStatement.setString(1, userLogin);
            rs = prepStatement.executeQuery();
            Long key = null;
            while (rs.next()) {
                key = rs.getLong("usr_key");
            }
            if (key == null || key == 0L) {
                return null;
            }
            return Long.valueOf(key);
        } catch (Exception e) {
            logger.error("Error in validate userLogin Name:" + e.getMessage(), e);
            throw e;
        } finally {
            if (rs != null) {
                rs.close();
            }
            if (prepStatement != null) {
                prepStatement.close();
            }
            if (oimConnection != null) {
                oimConnection.close();
            }
        }
    }

    public Long getAppInstanceObjKey(String appName) throws Exception {
        Connection oimConnection = null;
        PreparedStatement prepStatement = null;
        ResultSet rs = null;

        try {
            oimConnection = this.oimDataSource.getConnection();
            prepStatement = oimConnection.prepareStatement(OIMSql.GETAPPINSTANCE);
            prepStatement.setString(1, appName);
            rs = prepStatement.executeQuery();
            Long objkey = null;
            String aiName = null;
            while (rs.next()) {
                objkey = rs.getLong("object_key");
                aiName = rs.getString("svr_name");
            }
            if (objkey == null || objkey == 0L) {
                throw new Exception("Invalid APPINSTANCE Name:" + appName);
            }
            if (aiName == null || aiName.trim().isEmpty()) {
                throw new Exception("Invalid APPINSTANCE Name:" + appName);
            }

            return objkey;
        } catch (Exception e) {
            logger.error("Error in validate userLogin Name:" + e.getMessage(), e);
            throw e;
        } finally {
            if (rs != null) {
                rs.close();
            }
            if (prepStatement != null) {
                prepStatement.close();
            }
            if (oimConnection != null) {
                oimConnection.close();
            }
        }
    }

    public String getAppInstanceITresourceName(String appName) throws Exception {
        Connection oimConnection = null;
        PreparedStatement prepStatement = null;
        ResultSet rs = null;

        try {
            oimConnection = this.oimDataSource.getConnection();
            prepStatement = oimConnection.prepareStatement(OIMSql.GETAPPINSTANCE);
            prepStatement.setString(1, appName);
            rs = prepStatement.executeQuery();
            Long objkey = null;
            String aiName = null;
            while (rs.next()) {
                objkey = rs.getLong("object_key");
                aiName = rs.getString("svr_name");
            }
            if (objkey == null || objkey == 0L) {
                throw new Exception("Invalid APPINSTANCE Name:" + appName);
            }
            if (aiName == null || aiName.trim().isEmpty()) {
                throw new Exception("Invalid APPINSTANCE Name:" + appName);
            }

            return aiName;
        } catch (Exception e) {
            logger.error("Error in validate userLogin Name:" + e.getMessage(), e);
            throw e;
        } finally {
            if (rs != null) {
                rs.close();
            }
            if (prepStatement != null) {
                prepStatement.close();
            }
            if (oimConnection != null) {
                oimConnection.close();
            }
        }
    }

    public List<Long> getStuckAccounts(Long usrKey, Long objKey) throws Exception {
        Connection oimConnection = null;
        PreparedStatement prepStatement = null;
        ResultSet rs = null;
        List<Long> orcKeys = new ArrayList();

        try {
            oimConnection = this.oimDataSource.getConnection();
            prepStatement = oimConnection.prepareStatement(OIMSql.GETPROVISIONINGACCOUNTS);
            prepStatement.setLong(1, usrKey);
            prepStatement.setLong(2, objKey);
            rs = prepStatement.executeQuery();
            Long orckey = null;
            while (rs.next()) {
                orckey = rs.getLong("orc_key");
                if (orckey != null && orckey > 0L) {
                    orcKeys.add(orckey);
                }
            }
        } catch (Exception e) {
            logger.error("Error in validate userLogin Name:" + e.getMessage(), e);
            throw e;
        } finally {
            if (rs != null) {
                rs.close();
            }
            if (prepStatement != null) {
                prepStatement.close();
            }
            if (oimConnection != null) {
                oimConnection.close();
            }
        }
        return orcKeys;
    }

    public void clearProvisioning(Long orcKey, Long objKey) throws Exception {
        Connection oimConnection = null;
        PreparedStatement ps = null;

        try {
            oimConnection = this.oimDataSource.getConnection();
            ps = oimConnection.prepareStatement(OIMSql.UPDATEORC);
            ps.setLong(1, orcKey);
            int rc = ps.executeUpdate();
            ps.close();
            ps = oimConnection.prepareStatement(OIMSql.UPDATEOIU);
            ps.setLong(1, objKey);
            ps.setLong(2, objKey);
            ps.setLong(3, orcKey);
            ps.close();
            ps = oimConnection.prepareStatement(OIMSql.UPDATESCH);
            ps.setLong(1, orcKey);

        } catch (Exception e) {
            logger.error("SQLERROR:" + e.getMessage(), e);
            throw e;
        } finally {
            if (ps != null) {
                ps.close();
            }
            if (oimConnection != null) {
                oimConnection.close();
            }
        }
    }

}
