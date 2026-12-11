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

/** Relational cleanup tests include inheritance, grants, cascade hazards and changed ownership. */
class RacmComputeTest {
    private String url;
    private RacmCompute cleanup;
    private final String name = "test_compute_12345678123412341234123456789012";
    private final String marker = "owned-marker";
    private final String endpoint = "http://example.test/compute/api/domains/1";

    @BeforeEach
    void prepare() throws Exception {
        url = "jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MSSQLServer;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1";
        Settings settings = new Settings(new MockEnvironment().withProperty("test.namespace", "test")
                .withProperty("test.ledger-image", "image").withProperty("test.base-url", "http://example.test")
                .withProperty("test.racm-url", "http://racm")
                .withProperty("test.broker-signing-key", "MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDE=")
                .withProperty("test.racm-cleanup-enabled", "true")
                .withProperty("test.racm-jdbc-url", "jdbc:sqlserver://unused")
                .withProperty("test.racm-jdbc-user", "cleanup").withProperty("test.racm-jdbc-password", "secret"));
        cleanup = new RacmCompute(settings, () -> DriverManager.getConnection(url));
        sql("CREATE SCHEMA dbo");
        sql("CREATE TABLE dbo.t_ResourceContext(ID BIGINT PRIMARY KEY, uuid VARCHAR, label VARCHAR,"
                + "racmEndpoint VARCHAR)");
        sql("CREATE TABLE dbo.t_ComputeDomain(ID BIGINT PRIMARY KEY, name VARCHAR,description VARCHAR,"
                + "publisherDID VARCHAR,apiEndpoint VARCHAR,"
                + "resourceContextId BIGINT)");
        sql("CREATE TABLE dbo.t_DockerComputeDomain(ID BIGINT PRIMARY KEY REFERENCES dbo.t_ComputeDomain(ID))");
        sql("CREATE TABLE dbo.t_Resource(ID BIGINT PRIMARY KEY,"
                + "containerId BIGINT REFERENCES dbo.t_ResourceContext(ID))");
        sql("CREATE TABLE dbo.t_ComputeResource(ID BIGINT PRIMARY KEY,name VARCHAR,DTYPE VARCHAR,"
                + "containerId BIGINT REFERENCES dbo.t_ComputeDomain(ID),"
                + "resourceId BIGINT)");
        sql("CREATE TABLE dbo.t_DockerImage(ID BIGINT PRIMARY KEY REFERENCES dbo.t_ComputeResource(ID))");
        sql("CREATE TABLE dbo.t_AccessControl(ID BIGINT PRIMARY KEY,containerId BIGINT REFERENCES dbo.t_Resource(ID))");
        sql("CREATE TABLE dbo.t_Privilege(ID BIGINT PRIMARY KEY REFERENCES dbo.t_AccessControl(ID))");
        sql("CREATE TABLE dbo.t_RoleAssignment(ID BIGINT PRIMARY KEY REFERENCES dbo.t_AccessControl(ID))");
        sql("INSERT INTO dbo.t_ResourceContext VALUES(1,'uuid','" + name + "','" + endpoint + "')");
        sql("INSERT INTO dbo.t_ComputeDomain VALUES(2,'" + name + "','" + marker + "','1','" + endpoint + "',1)");
        sql("INSERT INTO dbo.t_DockerComputeDomain VALUES(2)");
        sql("INSERT INTO dbo.t_Resource VALUES(3,1),(4,1)");
        sql("INSERT INTO dbo.t_ComputeResource VALUES(5,'" + name + "','DockerImage',2,4)");
        sql("INSERT INTO dbo.t_DockerImage VALUES(5)");
        sql("INSERT INTO dbo.t_AccessControl VALUES(6,3),(7,4)");
        sql("INSERT INTO dbo.t_RoleAssignment VALUES(6)");
        sql("INSERT INTO dbo.t_Privilege VALUES(7)");
    }

    private void sql(String text) throws Exception {
        try (Connection c = DriverManager.getConnection(url); var s = c.createStatement()) {
            s.execute(text);
        }
    }

    private long contexts() throws Exception {
        try (Connection c = DriverManager.getConnection(url); var s = c.createStatement();
                var r = s.executeQuery("SELECT COUNT(*) FROM dbo.t_ResourceContext")) {
            r.next();
            return r.getLong(1);
        }
    }

    @Test
    void exactClosurePreviewRollsBackAndDeletionIsIdempotent() throws Exception {
        cleanup.remove(name, marker, endpoint, 1, "uuid", false);
        assertEquals(1, contexts());
        cleanup.remove(name, marker, endpoint, 1, "uuid", true);
        cleanup.remove(name, marker, endpoint, 1, "uuid", true);
        assertEquals(0, contexts());
    }

    @Test
    void unexpectedJobReferenceBlocksEvenWhenDatabaseWouldCascade() throws Exception {
        sql("CREATE TABLE dbo.t_Job(ID BIGINT PRIMARY KEY,computeDomainId BIGINT "
                + "REFERENCES dbo.t_ComputeDomain(ID) ON DELETE CASCADE)");
        sql("INSERT INTO dbo.t_Job VALUES(8,2)");
        assertThrows(ResponseStatusException.class, () -> cleanup.remove(name, marker, endpoint, 1, "uuid", true));
        assertEquals(1, contexts());
    }

    @Test
    void unconstrainedResourceLinkFromAnotherDomainBlocksDeletion() throws Exception {
        sql("INSERT INTO dbo.t_ComputeDomain VALUES(9,'other','other','99','other',NULL)");
        sql("INSERT INTO dbo.t_ComputeResource VALUES(10,'other','DockerImage',9,4)");
        assertThrows(ResponseStatusException.class, () -> cleanup.remove(name, marker, endpoint, 1, "uuid", true));
        assertEquals(1, contexts());
    }

    @Test
    void changedMarkerAndContextIdentityBlockAllDeletion() throws Exception {
        assertThrows(ResponseStatusException.class, () -> cleanup.remove(name, "other", endpoint, 1, "uuid", true));
        assertThrows(ResponseStatusException.class, () -> cleanup.remove(name, marker, endpoint, 1, "changed", true));
        assertEquals(1, contexts());
    }
}
