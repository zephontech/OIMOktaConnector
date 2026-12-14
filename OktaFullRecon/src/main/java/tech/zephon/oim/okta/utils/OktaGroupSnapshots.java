package tech.zephon.oim.okta.utils;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;

/** Publishes membership changes and the work they generate in a single transaction. */
public final class OktaGroupSnapshots {
    private static final String DRAFT_ROWS = "SELECT user_guid, group_guid FROM OKTA_GROUP_SNAPSHOT_ROW"
            + " WHERE it_resource_key = ? AND snapshot_id = ?";
    private static final String CURRENT_ROWS = "SELECT user_guid, group_guid FROM OKTA_USER_GROUPS WHERE group_guid LIKE ?";
    private static final String QUEUE_CHANGES = "MERGE INTO OKTA_GROUP_RECON_PENDING p USING ("
            + " SELECT user_guid FROM (" + DRAFT_ROWS + " MINUS " + CURRENT_ROWS + ")"
            + " UNION SELECT user_guid FROM (" + CURRENT_ROWS + " MINUS " + DRAFT_ROWS + ")"
            + ") changed ON (p.it_resource_key = ? AND p.user_guid = changed.user_guid)"
            + " WHEN MATCHED THEN UPDATE SET p.snapshot_id = ?"
            + " WHEN NOT MATCHED THEN INSERT (it_resource_key, user_guid, snapshot_id) VALUES (?, changed.user_guid, ?)";
    private static final String DELETE_REMOVED = "DELETE FROM OKTA_USER_GROUPS g WHERE g.group_guid LIKE ?"
            + " AND NOT EXISTS (SELECT 1 FROM OKTA_GROUP_SNAPSHOT_ROW s WHERE s.it_resource_key = ? AND s.snapshot_id = ?"
            + " AND s.user_guid = g.user_guid AND s.group_guid = g.group_guid)";
    private static final String INSERT_ADDED = "INSERT INTO OKTA_USER_GROUPS (user_guid, group_guid) "
            + DRAFT_ROWS + " MINUS " + CURRENT_ROWS;
    private static final int BATCH_SIZE = 5000;
    private static final int COMMIT_INTERVAL = 50000;

    private final DataSource dataSource;

    public OktaGroupSnapshots(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public LockedSnapshot lock(long resourceKey) throws SQLException {
        if (resourceKey <= 0) {
            throw new IllegalArgumentException("An OIM IT resource key is required for group reconciliation");
        }
        Connection connection = dataSource.getConnection();
        try {
            connection.setAutoCommit(false);
            LockedSnapshot locked = new LockedSnapshot(connection, resourceKey);
            locked.acquire();
            return locked;
        } catch (SQLException | RuntimeException e) {
            try {
                release(connection);
            } catch (SQLException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    public final class LockedSnapshot implements AutoCloseable {
        private final Connection connection;
        private final long resourceKey;
        private final String groupPattern;
        private Long publishedId;

        private LockedSnapshot(Connection connection, long resourceKey) {
            this.connection = connection;
            this.resourceKey = resourceKey;
            this.groupPattern = resourceKey + "~%";
        }

        private void acquire() throws SQLException {
            if (lockStateRow()) {
                return;
            }
            try {
                change(connection, "INSERT INTO OKTA_GROUP_SNAPSHOT (it_resource_key) VALUES (?)", resourceKey);
            } catch (SQLException e) {
                // A concurrent job may have initialized this resource after our SELECT.
                if ((e.getErrorCode() != 1 && !"23505".equals(e.getSQLState())) || !lockStateRow()) {
                    throw e;
                }
            }
        }

        private boolean lockStateRow() throws SQLException {
            try (PreparedStatement statement = prepare(connection, "SELECT snapshot_id FROM OKTA_GROUP_SNAPSHOT"
                    + " WHERE it_resource_key = ? FOR UPDATE NOWAIT", resourceKey);
                    ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return false;
                }
                long id = rows.getLong(1);
                publishedId = rows.wasNull() ? null : id;
                return true;
            }
        }

        public long publishedId() {
            if (publishedId == null) {
                throw new IllegalStateException("Run InsertOktaGroups for this application to publish its first snapshot");
            }
            return publishedId;
        }

        public Draft beginDraft() throws SQLException {
            long snapshotId;
            try (PreparedStatement statement = prepare(connection, "SELECT OKTA_GROUP_SNAPSHOT_SEQ.NEXTVAL FROM dual");
                    ResultSet rows = statement.executeQuery()) {
                rows.next();
                snapshotId = rows.getLong(1);
            }
            Connection draftConnection = dataSource.getConnection();
            try {
                draftConnection.setAutoCommit(false);
                change(draftConnection, "DELETE FROM OKTA_GROUP_SNAPSHOT_ROW WHERE it_resource_key = ?", resourceKey);
                draftConnection.commit();
                return new Draft(draftConnection, resourceKey, snapshotId);
            } catch (SQLException | RuntimeException e) {
                try {
                    release(draftConnection);
                } catch (SQLException cleanup) {
                    e.addSuppressed(cleanup);
                }
                throw e;
            }
        }

        public int publish(Draft draft) throws SQLException {
            if (resourceKey != draft.resourceKey) {
                throw new IllegalArgumentException("Draft belongs to a different IT resource");
            }
            draft.finish();
            long snapshotId = draft.id();
            int queued = change(connection, QUEUE_CHANGES, resourceKey, snapshotId, groupPattern,
                    groupPattern, resourceKey, snapshotId, resourceKey, snapshotId, resourceKey, snapshotId);
            change(connection, DELETE_REMOVED, groupPattern, resourceKey, snapshotId);
            change(connection, INSERT_ADDED, resourceKey, snapshotId, groupPattern);
            change(connection, "UPDATE OKTA_GROUP_SNAPSHOT SET snapshot_id = ?, published_at = CURRENT_TIMESTAMP"
                    + " WHERE it_resource_key = ?", snapshotId, resourceKey);
            change(connection, "DELETE FROM OKTA_GROUP_SNAPSHOT_ROW WHERE it_resource_key = ? AND snapshot_id = ?",
                    resourceKey, snapshotId);
            connection.commit();
            return queued;
        }

        public List<String> pendingUsers(String after, int limit) throws SQLException {
            List<String> users = new ArrayList<>();
            String sql = "SELECT user_guid FROM OKTA_GROUP_RECON_PENDING WHERE it_resource_key = ?"
                    + (after == null ? "" : " AND user_guid > ?") + " ORDER BY user_guid";
            try (PreparedStatement statement = after == null ? prepare(connection, sql, resourceKey)
                    : prepare(connection, sql, resourceKey, after)) {
                statement.setMaxRows(limit);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) users.add(rows.getString(1));
                }
            }
            return users;
        }

        public List<String> groupsForUser(String userGuid) throws SQLException {
            List<String> groups = new ArrayList<>();
            try (PreparedStatement statement = prepare(connection, "SELECT group_guid FROM OKTA_USER_GROUPS"
                    + " WHERE user_guid = ? AND group_guid LIKE ? ORDER BY group_guid", userGuid, groupPattern);
                    ResultSet rows = statement.executeQuery()) {
                while (rows.next()) groups.add(rows.getString(1));
            }
            return groups;
        }

        public void acknowledge(String userGuid) throws SQLException {
            // Commit each acknowledgement while retaining the resource lock on the main connection.
            try (Connection acknowledgement = dataSource.getConnection()) {
                acknowledgement.setAutoCommit(true);
                change(acknowledgement, "DELETE FROM OKTA_GROUP_RECON_PENDING WHERE it_resource_key = ? AND user_guid = ?",
                        resourceKey, userGuid);
            }
        }

        @Override
        public void close() throws SQLException {
            release(connection);
        }
    }

    public static final class Draft implements AutoCloseable {
        private final Connection connection;
        private final PreparedStatement insert;
        private final long resourceKey;
        private final long snapshotId;
        private long rowCount;
        private int pending;

        private Draft(Connection connection, long resourceKey, long snapshotId) throws SQLException {
            this.connection = connection;
            this.resourceKey = resourceKey;
            this.snapshotId = snapshotId;
            insert = prepare(connection, "INSERT INTO OKTA_GROUP_SNAPSHOT_ROW"
                    + " (it_resource_key, snapshot_id, user_guid, group_guid) VALUES (?, ?, ?, ?)", resourceKey, snapshotId);
        }

        public void add(String userGuid, String groupGuid) throws SQLException {
            insert.setString(3, userGuid);
            insert.setString(4, groupGuid);
            insert.addBatch();
            pending++;
            rowCount++;
            if (pending == BATCH_SIZE) flush();
            if (rowCount % COMMIT_INTERVAL == 0) connection.commit();
        }

        public long id() {
            return snapshotId;
        }

        public long rowCount() {
            return rowCount;
        }

        private void flush() throws SQLException {
            if (pending > 0) {
                insert.executeBatch();
                pending = 0;
            }
        }

        private void finish() throws SQLException {
            flush();
            connection.commit();
        }

        @Override
        public void close() throws SQLException {
            try {
                insert.close();
            } finally {
                release(connection);
            }
        }
    }

    private static PreparedStatement prepare(Connection connection, String sql, Object... values) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        try {
            for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
            return statement;
        } catch (SQLException e) {
            statement.close();
            throw e;
        }
    }

    private static int change(Connection connection, String sql, Object... values) throws SQLException {
        try (PreparedStatement statement = prepare(connection, sql, values)) {
            return statement.executeUpdate();
        }
    }

    private static void release(Connection connection) throws SQLException {
        try (Connection resource = connection) {
            if (!resource.getAutoCommit()) resource.rollback();
        }
    }
}
