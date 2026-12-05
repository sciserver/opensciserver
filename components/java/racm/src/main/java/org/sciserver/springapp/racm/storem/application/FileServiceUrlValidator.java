package org.sciserver.springapp.racm.storem.application;

import org.apache.commons.validator.routines.UrlValidator;

/** Allow .local fileservice hosts without changing JVM-wide domain validation. */
final class FileServiceUrlValidator extends UrlValidator {
    FileServiceUrlValidator(long options) {
        super(options);
    }

    @Override
    protected boolean isValidAuthority(String authority) {
        // .co.uk is recognized and the same length as .local, preserving hostname-length checks.
        // Substitute only for validation; the replacement is never resolved or used for requests.
        return super.isValidAuthority(authority) || authority != null
                && super.isValidAuthority(authority.replaceFirst("(?i)\\.local(?=(:[0-9]+)?$)", ".co.uk"));
    }
}
