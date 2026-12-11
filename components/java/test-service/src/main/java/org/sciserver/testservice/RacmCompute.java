package org.sciserver.testservice;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Transactional removal of the one-image toy domain's exact RACM context, never shared definitions. */
@Component
public class RacmCompute {
    record Row(String table, long id) { }

    private final Settings settings;
    private final RacmProfiles.Connections connections;

    /** Reuse opt-in RACM credentials, with bounded connections. */
    @Autowired
    public RacmCompute(Settings settings) {
        this(settings, () -> {
            Properties properties = new Properties();
            properties.setProperty("user", settings.racmJdbcUser);
            properties.setProperty("password", settings.racmJdbcPassword);
            properties.setProperty("loginTimeout", "5");
            properties.setProperty("socketTimeout", "10000");
            return DriverManager.getConnection(settings.racmJdbcUrl, properties);
        });
    }

    RacmCompute(Settings settings, RacmProfiles.Connections connections) {
        this.settings = settings;
        this.connections = connections;
    }

    private ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private PreparedStatement query(Connection c, String sql, Object... values) throws SQLException {
        PreparedStatement s = c.prepareStatement(sql);
        s.setQueryTimeout(10);
        for (int i = 0; i < values.length; i++) {
            s.setObject(i + 1, values[i]);
        }
        return s;
    }

    private long count(Connection c, String sql) throws SQLException {
        try (PreparedStatement s = query(c, sql); ResultSet r = s.executeQuery()) {
            r.next();
            return r.getLong(1);
        }
    }

    private String identifier(String name) {
        if (name == null || !name.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw conflict("Unexpected RACM schema identifier");
        }
        return "[" + name + "]";
    }

    private void descendants(Connection c, Row row, long domain, Set<Row> visited,
            Set<Row> visiting, List<Row> order)
            throws SQLException {
        if (visited.contains(row)) {
            return;
        }
        if (!visiting.add(row) || visiting.size() + visited.size() > 500) {
            throw conflict("Cyclic or oversized RACM compute dependency graph");
        }
        List<Row> children = new ArrayList<>();
        Set<String> actualKeys = new HashSet<>();
        Set<String> allowed = Set.of("t_DockerComputeDomain", "t_ComputeDomain", "t_ComputeResource",
                "t_DockerImage", "t_Resource", "t_AccessControl", "t_Privilege", "t_RoleAssignment");
        try (ResultSet keys = c.getMetaData().getExportedKeys(c.getCatalog(), "dbo", row.table())) {
            while (keys.next()) {
                String table = keys.getString("FKTABLE_NAME");
                String schema = keys.getString("FKTABLE_SCHEM");
                String column = keys.getString("FKCOLUMN_NAME");
                actualKeys.add(table + "." + column);
                if (!"dbo".equalsIgnoreCase(schema) || !"ID".equalsIgnoreCase(keys.getString("PKCOLUMN_NAME"))
                        || keys.getShort("KEY_SEQ") != 1
                        || !java.util.Objects.equals(c.getCatalog(), keys.getString("FKTABLE_CAT"))) {
                    throw conflict("Unsupported RACM compute reference; cleanup refused");
                }
                try (PreparedStatement s = query(c, "SELECT ID FROM dbo." + identifier(table)
                        + " WHERE " + identifier(column) + " = ?", row.id()); ResultSet r = s.executeQuery()) {
                    while (r.next()) {
                        if (!allowed.contains(table)) {
                            throw conflict("RACM compute has dependent rows in " + table + "; cleanup refused");
                        }
                        children.add(new Row(table, r.getLong(1)));
                    }
                }
            }
        }
        // These two repository-schema links have indexes but no FK constraints.
        if ("t_ResourceContext".equals(row.table())) {
            try (PreparedStatement s = query(c,
                    "SELECT ID FROM dbo.t_ComputeDomain WHERE resourceContextId=?", row.id());
                    ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    if (r.getLong(1) != domain) {
                        throw conflict("Unexpected RACM domain references the toy context");
                    }
                    children.add(new Row("t_ComputeDomain", domain));
                }
            }
        }
        if ("t_Resource".equals(row.table())) {
            try (PreparedStatement s = query(c,
                    "SELECT ID,containerId FROM dbo.t_ComputeResource WHERE resourceId=?", row.id());
                    ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    if (r.getLong(2) != domain) {
                        throw conflict("Another compute domain references a toy resource");
                    }
                    children.add(new Row("t_ComputeResource", r.getLong(1)));
                }
            }
        }
        Set<String> required = switch (row.table()) {
            case "t_ResourceContext" -> Set.of("t_Resource.containerId");
            case "t_ComputeDomain" -> Set.of("t_DockerComputeDomain.ID", "t_ComputeResource.containerId");
            case "t_Resource" -> Set.of("t_AccessControl.containerId");
            case "t_ComputeResource" -> Set.of("t_DockerImage.ID");
            case "t_AccessControl" -> Set.of("t_Privilege.ID", "t_RoleAssignment.ID");
            default -> Set.of();
        };
        if (!actualKeys.containsAll(required)) {
            throw conflict("Expected RACM compute dependency metadata is missing; cleanup refused");
        }
        for (Row child : children) {
            descendants(c, child, domain, visited, visiting, order);
        }
        visiting.remove(row);
        visited.add(row);
        order.add(row);
    }

    /** Called only after the coordinator verifies all compute workloads are absent. */
    void remove(String name, String marker, String endpoint, long computeId, String uuid, boolean delete) {
        if (!settings.racmCleanupEnabled || !name.matches("test_compute_[a-f0-9]{32}") || computeId <= 0) {
            throw conflict("RACM compute cleanup requires an exact owned fixture and RACM cleanup enabled");
        }
        try (Connection c = connections.open()) {
            c.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
            c.setAutoCommit(false);
            try {
                if (c.getMetaData().getDatabaseProductName().contains("Microsoft SQL Server")
                        && (count(c, "SELECT HAS_PERMS_BY_NAME(DB_NAME(), 'DATABASE', 'VIEW DEFINITION')") != 1
                        || count(c, "SELECT COUNT(*) FROM sys.foreign_keys "
                                + "WHERE is_disabled=1 OR is_not_trusted=1") != 0
                        || count(c, "SELECT COUNT(*) FROM sys.triggers WHERE is_disabled=0 AND parent_id IN "
                                + "(OBJECT_ID('dbo.t_ComputeDomain'),OBJECT_ID('dbo.t_ComputeResource'),"
                                + "OBJECT_ID('dbo.t_Resource'),OBJECT_ID('dbo.t_ResourceContext'),"
                                + "OBJECT_ID('dbo.t_AccessControl'),OBJECT_ID('dbo.t_DockerImage'),"
                                + "OBJECT_ID('dbo.t_DockerComputeDomain'),OBJECT_ID('dbo.t_Privilege'),"
                                + "OBJECT_ID('dbo.t_RoleAssignment'))") != 0)) {
                    throw conflict("Trusted complete RACM metadata and no custom cleanup triggers required");
                }
                long context = 0;
                try (PreparedStatement s = query(c, "SELECT ID,uuid,label,racmEndpoint FROM dbo.t_ResourceContext "
                        + "WHERE uuid=?", uuid); ResultSet r = s.executeQuery()) {
                    if (r.next()) {
                        context = r.getLong("ID");
                        if (!name.equals(r.getString("label")) || !endpoint.equals(r.getString("racmEndpoint"))
                                || r.next()) {
                            throw conflict("RACM compute context ownership changed");
                        }
                    }
                }
                if (context == 0) {
                    try (PreparedStatement s = query(c, "SELECT COUNT(*) FROM dbo.t_ComputeDomain WHERE apiEndpoint=?",
                            endpoint); ResultSet r = s.executeQuery()) {
                        r.next();
                        if (r.getLong(1) != 0) {
                            throw conflict("Saved RACM context disappeared but domain remains; cleanup refused");
                        }
                    }
                }
                if (context != 0) {
                    long domain;
                    try (PreparedStatement s = query(c, "SELECT ID,name,description,publisherDID,apiEndpoint "
                            + "FROM dbo.t_ComputeDomain WHERE resourceContextId=?", context);
                            ResultSet r = s.executeQuery()) {
                        if (!r.next()) {
                            throw conflict("RACM compute domain disappeared");
                        }
                        domain = r.getLong("ID");
                        if (!name.equals(r.getString("name"))
                                || !marker.equals(r.getString("description"))
                                || !Long.toString(computeId).equals(r.getString("publisherDID"))
                                || !endpoint.equals(r.getString("apiEndpoint")) || r.next()) {
                            throw conflict("RACM compute domain ownership changed");
                        }
                    }
                    try (PreparedStatement s = query(c, "SELECT cr.name,cr.DTYPE FROM dbo.t_ComputeResource cr "
                            + "JOIN dbo.t_ComputeDomain d ON cr.containerId=d.ID WHERE d.resourceContextId=?", context);
                            ResultSet r = s.executeQuery()) {
                        if (!r.next() || !name.equals(r.getString("name"))
                                || !"DockerImage".equals(r.getString("DTYPE")) || r.next()) {
                            throw conflict("RACM toy compute has unexpected resources");
                        }
                    }
                    try (PreparedStatement s = query(c, "SELECT COUNT(*) FROM dbo.t_Resource WHERE containerId=?",
                            context); ResultSet r = s.executeQuery()) {
                        r.next();
                        if (r.getLong(1) != 2) {
                            throw conflict("RACM toy compute has unexpected context resources");
                        }
                    }
                    try (PreparedStatement s = query(c, "SELECT COUNT(*) FROM dbo.t_ComputeResource cr "
                            + "JOIN dbo.t_Resource r ON cr.resourceId=r.ID WHERE cr.containerId=? AND r.containerId=?",
                            domain, context); ResultSet r = s.executeQuery()) {
                        r.next();
                        if (r.getLong(1) != 1) {
                            throw conflict("RACM compute image points outside its owned context");
                        }
                    }
                    List<Row> order = new ArrayList<>();
                    descendants(c, new Row("t_ResourceContext", context), domain,
                            new HashSet<>(), new HashSet<>(), order);
                    for (Row row : order) {
                        try (PreparedStatement s = query(c,
                                "DELETE FROM dbo." + identifier(row.table()) + " WHERE ID=?", row.id())) {
                            if (s.executeUpdate() != 1) {
                                throw conflict("RACM compute changed during cleanup");
                            }
                        }
                    }
                }
                if (delete) {
                    c.commit();
                } else {
                    c.rollback();
                }
            } catch (SQLException | RuntimeException exception) {
                c.rollback();
                throw exception;
            }
        } catch (SQLException exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "RACM compute cleanup unavailable; ownership retained for retry", exception);
        }
    }
}
