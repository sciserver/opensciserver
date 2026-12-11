package org.sciserver.testservice;

import java.net.URI;
import java.nio.file.Path;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Deployment-controlled settings; API callers cannot change these. */
@Component
public class Settings {
    final String toyComputeImage;
    final String toyComputeNamespace;
    final String toyComputePublicUrl;
    final boolean computeCleanupEnabled;
    final String computeJdbcUrl;
    final String computeJdbcUser;
    final String computeJdbcPassword;
    final boolean racmCleanupEnabled;
    final String racmJdbcUrl;
    final String racmJdbcUser;
    final String racmJdbcPassword;
    final String toyFileserviceImage;
    final String toyNfsImage;
    final String toyLogHost;
    final String toyLogExchange;
    final String toyLogQueue;
    final String harnessImage;
    final String harnessBrokerUrl;
    final String harnessPullSecret;
    final int harnessDeadline;
    final String ledgerImage;
    final int leaseSeconds;
    final String namespace;
    final boolean accountBrokerEnabled;
    final String accountAdminUser;
    final String accountAdminPassword;
    final String accountKeystoneUrl;
    final String baseUrl;
    final String racmUrl;
    final String owner;
    final byte[] signingKey;
    final URI kubernetes;
    final Path tokenFile;
    final Path caFile;

    /** Read and validate deployment-controlled configuration. */
    public Settings(Environment env) {
        computeCleanupEnabled = env.getProperty("test.compute-cleanup-enabled", Boolean.class, false);
        computeJdbcUrl = env.getProperty("test.compute-jdbc-url", "");
        computeJdbcUser = env.getProperty("test.compute-jdbc-user", "");
        computeJdbcPassword = env.getProperty("test.compute-jdbc-password", "");
        if (computeCleanupEnabled && (!computeJdbcUrl.startsWith("jdbc:mysql://")
                || computeJdbcUser.isBlank() || computeJdbcPassword.isBlank())) {
            throw new IllegalArgumentException("Compute cleanup requires MySQL connection credentials");
        }
        racmCleanupEnabled = env.getProperty("test.racm-cleanup-enabled", Boolean.class, false);
        racmJdbcUrl = env.getProperty("test.racm-jdbc-url", "");
        racmJdbcUser = env.getProperty("test.racm-jdbc-user", "");
        racmJdbcPassword = env.getProperty("test.racm-jdbc-password", "");
        if (racmCleanupEnabled && (!racmJdbcUrl.startsWith("jdbc:sqlserver://")
                || racmJdbcUser.isBlank() || racmJdbcPassword.isBlank())) {
            throw new IllegalArgumentException("RACM cleanup requires SQL Server connection credentials");
        }
        toyFileserviceImage = env.getProperty("test.toy-fileservice-image", "");
        toyNfsImage = env.getProperty("test.toy-nfs-image", "ghcr.io/kubernetes-sigs/nfs-ganesha:V6.5");
        toyLogHost = env.getProperty("test.toy-log-host", "");
        toyLogExchange = env.getProperty("test.toy-log-exchange", "");
        toyLogQueue = env.getProperty("test.toy-log-queue", "");
        harnessImage = env.getProperty("test.harness-image", "");
        harnessBrokerUrl = env.getProperty("test.harness-broker-url", "").replaceAll("/+$", "");
        harnessPullSecret = env.getProperty("test.harness-pull-secret", "");
        harnessDeadline = env.getProperty("test.harness-deadline-seconds", Integer.class, 600);
        accountBrokerEnabled = env.getProperty("test.account-broker-enabled", Boolean.class, false);
        accountAdminUser = env.getProperty("test.account-admin-user", "");
        accountAdminPassword = env.getProperty("test.account-admin-password", "");
        accountKeystoneUrl = env.getProperty("test.account-keystone-url", "").replaceAll("/+$", "");
        ledgerImage = env.getRequiredProperty("test.ledger-image");
        leaseSeconds = env.getProperty("test.account-lease-seconds", Integer.class, 1980);
        namespace = env.getRequiredProperty("test.namespace");
        baseUrl = env.getRequiredProperty("test.base-url");
        racmUrl = env.getRequiredProperty("test.racm-url").replaceAll("/+$", "");
        signingKey = java.util.Base64.getDecoder().decode(env.getRequiredProperty("test.broker-signing-key"));
        toyComputeImage = env.getProperty("test.toy-compute-image", "");
        toyComputeNamespace = env.getProperty("test.toy-compute-namespace", "");
        toyComputePublicUrl = env.getProperty("test.toy-compute-public-url", baseUrl + "/toy-compute/");
        owner = env.getProperty("test.owner", "sciserver-tests");
        kubernetes = URI.create(env.getProperty("test.kubernetes-url", "https://kubernetes.default.svc"));
        tokenFile = Path.of(env.getProperty("test.token-file",
                "/var/run/secrets/kubernetes.io/serviceaccount/token"));
        caFile = Path.of(env.getProperty("test.ca-file",
                "/var/run/secrets/kubernetes.io/serviceaccount/ca.crt"));
        if (!namespace.matches("[a-z0-9][a-z0-9-]{0,62}") || !owner.matches("[a-z0-9][a-z0-9-]{0,40}")
                || ledgerImage.isBlank() || leaseSeconds < 1 || signingKey.length < 32) {
            throw new IllegalArgumentException("Invalid test-service configuration");
        }
        if (!harnessImage.isBlank()) {
            URI broker = URI.create(harnessBrokerUrl);
            if (!("http".equals(broker.getScheme()) || "https".equals(broker.getScheme()))
                    || broker.getHost() == null || broker.getUserInfo() != null || broker.getQuery() != null
                    || broker.getFragment() != null || harnessDeadline < 30 || harnessDeadline > 1800
                    || leaseSeconds < harnessDeadline + 60) {
                throw new IllegalArgumentException("Invalid harness URL, deadline or account lease");
            }
        }
        if (accountBrokerEnabled && (accountAdminUser.isBlank() || accountAdminPassword.isBlank())) {
            throw new IllegalArgumentException("Account broker requires dedicated cleanup credentials");
        }
        if (accountBrokerEnabled) {
            URI uri = URI.create(accountKeystoneUrl);
            if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                    || uri.getHost() == null || uri.getUserInfo() != null
                    || uri.getQuery() != null || uri.getFragment() != null || !uri.getPath().endsWith("/v3")) {
                throw new IllegalArgumentException("Account broker requires a Keystone v3 URL");
            }
        }
        for (String url : new String[] {baseUrl, racmUrl}) {
            URI uri = URI.create(url);
            if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                    || uri.getHost() == null || uri.getUserInfo() != null
                    || uri.getQuery() != null || uri.getFragment() != null) {
                throw new IllegalArgumentException("Invalid configured service URL");
            }
        }
    }
}
