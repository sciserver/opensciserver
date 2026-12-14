package org.sciserver.testservice;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Internal unwinder for exact owned, unused registration rows; never a general deletion API. */
@Component
public class ComputeRegistrations {
    @FunctionalInterface
    interface Connections {
        Connection open() throws SQLException;
    }

    record Owned(String generation, long domainId, long imageId, long clusterId) { }

    private final Settings settings;
    private final Connections connections;

    /** Use explicit opt-in MySQL credentials, with bounded connection and query timeouts. */
    @Autowired
    public ComputeRegistrations(Settings settings) {
        this(settings, () -> {
            Properties properties = new Properties();
            properties.setProperty("user", settings.computeJdbcUser);
            properties.setProperty("password", settings.computeJdbcPassword);
            properties.setProperty("connectTimeout", "5000");
            properties.setProperty("socketTimeout", "10000");
            return DriverManager.getConnection(settings.computeJdbcUrl, properties);
        });
    }

    ComputeRegistrations(Settings settings, Connections connections) {
        this.settings = settings;
        this.connections = connections;
    }

    private ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }

    private PreparedStatement query(Connection connection, String sql, long id) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        statement.setQueryTimeout(10);
        statement.setLong(1, id);
        return statement;
    }

    private String identifier(String value) {
        if (value == null || !value.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw conflict("Unexpected compute schema identifier; cleanup refused");
        }
        return "`" + value + "`";
    }

    private boolean owned(Connection connection, String table, long id, Owned record) throws SQLException {
        if (id == 0) {
            return false;
        }
        String sql = "SELECT * FROM " + identifier(table) + " WHERE id = ? FOR UPDATE";
        try (PreparedStatement statement = query(connection, sql, id); ResultSet rows = statement.executeQuery()) {
            if (!rows.next()) {
                return false;
            }
            String name = "test_compute_" + record.generation().replace("-", "");
            String marker = "test-service toy compute " + settings.owner + " " + record.generation();
            if (!name.equals(rows.getString("name")) || !marker.equals(rows.getString("description"))
                    || !"domain".equals(table) && record.domainId() != rows.getLong("domain_id")) {
                throw conflict("Compute registration ownership changed; cleanup refused");
            }
            return true;
        }
    }

    private void noReferences(Connection connection, String table, long id) throws SQLException {
        // Check every declared FK, including CASCADE references and future schema additions.
        try (ResultSet keys = connection.getMetaData().getExportedKeys(connection.getCatalog(), null, table)) {
            while (keys.next()) {
                if (!"id".equalsIgnoreCase(keys.getString("PKCOLUMN_NAME"))
                        || keys.getShort("KEY_SEQ") != 1) {
                    throw conflict("Unexpected compute foreign key; cleanup refused");
                }
                if (!java.util.Objects.equals(connection.getCatalog(), keys.getString("FKTABLE_CAT"))) {
                    throw conflict("Cross-database compute dependency; cleanup refused");
                }
                String child = identifier(keys.getString("FKTABLE_NAME"));
                String column = identifier(keys.getString("FKCOLUMN_NAME"));
                try (PreparedStatement statement = query(connection,
                        "SELECT COUNT(*) FROM " + child + " WHERE " + column + " = ?", id);
                        ResultSet rows = statement.executeQuery()) {
                    rows.next();
                    if (rows.getLong(1) != 0) {
                        throw conflict("Compute registration still has dependent rows in " + child
                                + "; stop and remove dependents before retrying");
                    }
                }
            }
        }
    }

    Owned discover(String generation) {
        UUID.fromString(generation);
        if (!settings.computeCleanupEnabled) {
            throw conflict("Enable testService.computeCleanup.enabled before creating toy compute");
        }
        long[] ids = new long[3];
        try (Connection connection = connections.open()) {
            int i = 0;
            for (String table : List.of("domain", "executable_image", "k8s_cluster")) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT id, description FROM " + identifier(table) + " WHERE name = ?")) {
                    statement.setQueryTimeout(10);
                    statement.setString(1, "test_compute_" + generation.replace("-", ""));
                    try (ResultSet rows = statement.executeQuery()) {
                        if (rows.next()) {
                            ids[i] = rows.getLong(1);
                            if (!("test-service toy compute " + settings.owner + " " + generation)
                                    .equals(rows.getString(2)) || rows.next()) {
                                throw conflict("Ambiguous or changed compute ownership; refusing adoption");
                            }
                        }
                    }
                }
                i++;
            }
            Owned record = new Owned(generation, ids[0], ids[1], ids[2]);
            if (ids[0] != 0) {
                owned(connection, "domain", ids[0], record);
            }
            if (ids[1] != 0) {
                owned(connection, "executable_image", ids[1], record);
            }
            if (ids[2] != 0) {
                owned(connection, "k8s_cluster", ids[2], record);
            }
            return record;
        } catch (SQLException exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Compute registration SQL discovery unavailable; saved intent retained");
        }
    }

    long node(String generation) {
        try (Connection c = connections.open(); PreparedStatement s = c.prepareStatement(
                "SELECT id,description FROM node WHERE name=?")) {
            s.setQueryTimeout(10);
            s.setString(1, "test_compute_" + generation.replace("-", ""));
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) {
                    return 0;
                }
                long id = r.getLong(1);
                if (!("test-service toy compute " + settings.owner + " " + generation)
                        .equals(r.getString(2)) || r.next()) {
                    throw conflict("Compute bookkeeping node ownership changed");
                }
                return id;
            }
        } catch (SQLException exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Compute node discovery unavailable");
        }
    }

    java.util.List<java.util.Map<String, Object>> containers(Owned record) {
        try (Connection c = connections.open(); PreparedStatement s = query(c,
                "SELECT id,external_ref,user_id,status FROM executable_container WHERE executable_image_id=?",
                record.imageId()); ResultSet r = s.executeQuery()) {
            java.util.List<java.util.Map<String, Object>> result = new java.util.ArrayList<>();
            while (r.next()) {
                if (result.size() >= 10) {
                    throw conflict("Unexpected number of toy compute containers; inspect before cleanup");
                }
                result.add(java.util.Map.of("id", r.getLong(1), "externalRef", r.getString(2),
                        "userId", r.getString(3), "status", r.getString(4)));
            }
            return result;
        } catch (SQLException exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Compute container inspection unavailable");
        }
    }

    void purgeContainer(Owned record, long id, String userId, String externalRef) {
        try (Connection c = connections.open()) {
            c.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
            c.setAutoCommit(false);
            try {
                owned(c, "executable_image", record.imageId(), record);
                try (PreparedStatement s = query(c, "SELECT executable_image_id,user_id,external_ref,status "
                        + "FROM executable_container WHERE id=? FOR UPDATE", id); ResultSet r = s.executeQuery()) {
                    if (r.next() && (r.getLong(1) != record.imageId() || !userId.equals(r.getString(2))
                            || !externalRef.equals(r.getString(3)) || !"DELETED".equals(r.getString(4)))) {
                        throw conflict("Container ownership/status changed; refusing history cleanup");
                    }
                }
                noReferences(c, "executable_container", id);
                try (PreparedStatement s = query(c, "DELETE FROM executable_container WHERE id=?", id)) {
                    s.executeUpdate();
                }
                c.commit();
            } catch (SQLException | RuntimeException exception) {
                c.rollback();
                throw exception;
            }
        } catch (SQLException exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Compute container history cleanup unavailable");
        }
    }

    /** The legacy GET /admin/slots omits its last node; read exact owned rows instead. */
    java.util.Set<Integer> slots(Owned record, long nodeId) {
        try (Connection c = connections.open()) {
            if (!owned(c, "node", nodeId, record)) {
                throw conflict("Compute bookkeeping node disappeared");
            }
            java.util.Set<Integer> ports = new java.util.HashSet<>();
            try (PreparedStatement s = query(c, "SELECT port_number FROM slot WHERE node_id=?", nodeId);
                    ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    int port = r.getInt(1);
                    if (port < 18001 || port > 18004 || !ports.add(port)) {
                        throw conflict("Unexpected compute bookkeeping slots; remove and recreate toy compute");
                    }
                }
            }
            return ports;
        } catch (SQLException exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Compute slot discovery unavailable");
        }
    }

    private void bookkeeping(Connection c, Owned record, long nodeId) throws SQLException {
        if (nodeId == 0) {
            return;
        }
        if (!owned(c, "node", nodeId, record)) {
            return;
        }
        java.util.List<Long> slots = new java.util.ArrayList<>();
        try (PreparedStatement s = query(c, "SELECT id,port_number FROM slot WHERE node_id=? FOR UPDATE", nodeId);
                ResultSet r = s.executeQuery()) {
            while (r.next()) {
                if (r.getInt(2) < 18001 || r.getInt(2) > 18004) {
                    throw conflict("Unexpected compute bookkeeping slots");
                }
                slots.add(r.getLong(1));
            }
        }
        for (long slot : slots) {
            noReferences(c, "slot", slot);
            try (PreparedStatement s = query(c, "DELETE FROM slot WHERE id=?", slot)) {
                s.executeUpdate();
            }
        }
        noReferences(c, "node", nodeId);
        try (PreparedStatement s = query(c, "DELETE FROM node WHERE id=?", nodeId)) {
            s.executeUpdate();
        }
    }

    /** Caller must first remove RACM grants/registrations and verify workload absence. Preview rolls back. */
    void unwind(Owned record, boolean delete) {
        unwind(record, 0, delete);
    }

    void unwind(Owned record, long nodeId, boolean delete) {
        if (!settings.computeCleanupEnabled) {
            throw conflict("Enable testService.computeCleanup.enabled before compute fixture cleanup");
        }
        try {
            if (record == null || record.domainId() <= 0 || record.imageId() < 0 || record.clusterId() < 0
                    || !UUID.fromString(record.generation()).toString().equals(record.generation())) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException | NullPointerException exception) {
            throw conflict("Invalid compute ownership record");
        }
        try (Connection connection = connections.open()) {
            connection.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
            connection.setAutoCommit(false);
            try {
                // Lock and verify all identities before deleting anything; never adopt by matching name alone.
                boolean domain = owned(connection, "domain", record.domainId(), record);
                boolean image = owned(connection, "executable_image", record.imageId(), record);
                boolean cluster = owned(connection, "k8s_cluster", record.clusterId(), record);
                bookkeeping(connection, record, nodeId);
                List<String> tables = List.of("k8s_cluster", "executable_image", "domain");
                long[] ids = {record.clusterId(), record.imageId(), record.domainId()};
                boolean[] present = {cluster, image, domain};
                for (int i = 0; i < tables.size(); i++) {
                    if (!present[i]) {
                        continue;
                    }
                    noReferences(connection, tables.get(i), ids[i]);
                    try (PreparedStatement statement = query(connection,
                            "DELETE FROM " + identifier(tables.get(i)) + " WHERE id = ?", ids[i])) {
                        if (statement.executeUpdate() != 1) {
                            throw conflict("Compute registration changed during cleanup");
                        }
                    }
                }
                if (delete) {
                    connection.commit();
                } else {
                    connection.rollback();
                }
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        } catch (SQLException exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Compute registration SQL cleanup unavailable; ownership retained for retry");
        }
    }
}
