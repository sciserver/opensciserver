package org.sciserver.testservice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;

/** Real relational transactions exercise ownership, cascading dependencies and idempotent retries. */
class ComputeRegistrationsTest {
    private final String generation = "12345678-1234-1234-1234-123456789012";
    private String url;
    private ComputeRegistrations cleanup;
    private final ComputeRegistrations.Owned owned = new ComputeRegistrations.Owned(generation, 1, 2, 3);

    @BeforeEach
    void prepare() throws Exception {
        url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        Settings settings = new Settings(new MockEnvironment().withProperty("test.namespace", "test")
                .withProperty("test.ledger-image", "image").withProperty("test.base-url", "http://example.test")
                .withProperty("test.racm-url", "http://racm")
                .withProperty("test.broker-signing-key", "MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDE=")
                .withProperty("test.compute-cleanup-enabled", "true")
                .withProperty("test.compute-jdbc-url", "jdbc:mysql://unused/compute")
                .withProperty("test.compute-jdbc-user", "cleanup")
                .withProperty("test.compute-jdbc-password", "secret"));
        cleanup = new ComputeRegistrations(settings, () -> DriverManager.getConnection(url));
        sql("CREATE TABLE domain(id BIGINT PRIMARY KEY, name VARCHAR(50), description VARCHAR(255))");
        for (String table : new String[] {"executable_image", "k8s_cluster"}) {
            sql("CREATE TABLE " + table + "(id BIGINT PRIMARY KEY, name VARCHAR(50), description VARCHAR(255),"
                    + "domain_id BIGINT REFERENCES domain(id) ON DELETE CASCADE)");
        }
        String values = "'test_compute_" + generation.replace("-", "")
                + "','test-service toy compute sciserver-tests " + generation + "'";
        sql("INSERT INTO domain VALUES(1," + values + ")");
        sql("INSERT INTO executable_image VALUES(2," + values + ",1)");
        sql("INSERT INTO k8s_cluster VALUES(3," + values + ",1)");
    }

    private void sql(String sql) throws Exception {
        try (Connection connection = DriverManager.getConnection(url); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private long count(String table) throws Exception {
        try (Connection connection = DriverManager.getConnection(url); var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rows.next();
            return rows.getLong(1);
        }
    }

    private void bookkeeping() throws Exception {
        sql("CREATE TABLE node(id BIGINT PRIMARY KEY, name VARCHAR(50), description VARCHAR(255),"
                + "domain_id BIGINT REFERENCES domain(id))");
        sql("CREATE TABLE slot(id BIGINT PRIMARY KEY, node_id BIGINT REFERENCES node(id), port_number INT)");
        sql("INSERT INTO node VALUES(4,'test_compute_" + generation.replace("-", "")
                + "','test-service toy compute sciserver-tests " + generation + "',1)");
        sql("INSERT INTO slot VALUES(5,4,18001),(6,4,18002),(7,4,18003),(8,4,18004)");
    }

    @Test
    void slotDiscoveryReadsOwnedRowsAndRejectsChangedOwnership() throws Exception {
        bookkeeping();
        assertEquals(java.util.Set.of(18001, 18002, 18003, 18004), cleanup.slots(owned, 4));
        sql("UPDATE node SET description='foreign' WHERE id=4");
        assertThrows(ResponseStatusException.class, () -> cleanup.slots(owned, 4));
    }

    @Test
    void unusedDuplicateSlotsCanBeRemovedButNotAdoptedForDeployment() throws Exception {
        bookkeeping();
        sql("INSERT INTO slot VALUES(9,4,18001),(10,4,18002),(11,4,18003),(12,4,18004)");
        assertThrows(ResponseStatusException.class, () -> cleanup.slots(owned, 4));
        cleanup.unwind(owned, 4, true);
        assertEquals(0, count("slot"));
        assertEquals(0, count("node"));
        assertEquals(0, count("domain"));
        cleanup.unwind(owned, 4, true);
    }

    @Test
    void referencedDuplicateSlotsBlockRemovalAndRollback() throws Exception {
        bookkeeping();
        sql("INSERT INTO slot VALUES(9,4,18001)");
        sql("CREATE TABLE future_usage(id BIGINT PRIMARY KEY, slot_id BIGINT REFERENCES slot(id) ON DELETE CASCADE)");
        sql("INSERT INTO future_usage VALUES(1,9)");
        assertThrows(ResponseStatusException.class, () -> cleanup.unwind(owned, 4, true));
        assertEquals(5, count("slot"));
        assertEquals(1, count("node"));
        assertEquals(1, count("domain"));
    }

    @Test
    void unexpectedSlotPortStillBlocksRemoval() throws Exception {
        bookkeeping();
        sql("INSERT INTO slot VALUES(9,4,19000)");
        assertThrows(ResponseStatusException.class, () -> cleanup.unwind(owned, 4, true));
        assertEquals(5, count("slot"));
    }

    @Test
    void previewRollsBackAndDeletionCanBeRetried() throws Exception {
        cleanup.unwind(owned, false);
        assertEquals(1, count("domain"));
        assertEquals(1, count("k8s_cluster"));
        cleanup.unwind(owned, true);
        cleanup.unwind(owned, true);
        assertEquals(0, count("domain"));
        assertEquals(0, count("executable_image"));
        assertEquals(0, count("k8s_cluster"));
    }

    @Test
    void changedOwnershipBlocksAllDeletion() throws Exception {
        sql("UPDATE executable_image SET description='borrowed' WHERE id=2");
        assertThrows(ResponseStatusException.class, () -> cleanup.unwind(owned, true));
        assertEquals(1, count("domain"));
        assertEquals(1, count("k8s_cluster"));
    }

    @Test
    void unexpectedCascadeChildBlocksAndRollsBackEarlierDeletes() throws Exception {
        sql("CREATE TABLE future_dependency(id BIGINT PRIMARY KEY, domain_id BIGINT "
                + "REFERENCES domain(id) ON DELETE CASCADE)");
        sql("INSERT INTO future_dependency VALUES(8,1)");
        assertThrows(ResponseStatusException.class, () -> cleanup.unwind(owned, true));
        assertEquals(1, count("domain"));
        assertEquals(1, count("executable_image"));
        assertEquals(1, count("k8s_cluster"));
    }

    @Test
    void containerReferencesPreventImageRemoval() throws Exception {
        sql("CREATE TABLE executable_container(id BIGINT PRIMARY KEY, executable_image_id BIGINT "
                + "REFERENCES executable_image(id))");
        sql("INSERT INTO executable_container VALUES(9,2)");
        assertThrows(ResponseStatusException.class, () -> cleanup.unwind(owned, true));
        assertEquals(1, count("k8s_cluster"));
    }
}
