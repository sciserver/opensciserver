package org.sciserver.springapp.racm.storem.application;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.commons.validator.routines.UrlValidator;
import org.junit.jupiter.api.Test;

class FileServiceUrlValidatorTest {
    private final UrlValidator validator = new FileServiceUrlValidator(
            UrlValidator.ALLOW_LOCAL_URLS + UrlValidator.NO_FRAGMENTS);

    @Test
    void acceptsLocalHostsAndPreservesExistingUrls() {
        for (String url : new String[] {
                "http://pitchshift.local/sciserver/toy-fileservice/",
                "https://host.dev.LOCAL:8443/api/", "http://host.local:65535/",
                "http://pitchshift/api/", "http://192.168.1.1/api/", "https://example.org/api/"}) {
            assertTrue(validator.isValid(url), url);
        }
        assertFalse(new UrlValidator(UrlValidator.ALLOW_LOCAL_URLS)
                .isValid("http://pitchshift.local/api/"));
    }

    @Test
    void rejectsInvalidHostsPortsPathsAndFragments() {
        for (String url : new String[] {
                "http://-host.local/", "http://host-.local/", "http://host..local/",
                "http://host_local.local/", "http://host.local:65536/", "http://host.local:-1/",
                "http://host.local:abc/", "http://host.local.evilunknownsuffix/",
                "http://host.local/../escape", "http://host.local/#fragment",
                "http://host.local//path", "bogus://host.local/"}) {
            assertFalse(validator.isValid(url), url);
        }
        assertFalse(validator.isValid(null));
    }
}
