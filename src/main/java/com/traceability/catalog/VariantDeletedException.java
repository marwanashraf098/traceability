package com.traceability.catalog;

import com.traceability.ApiException;
import org.springframework.http.HttpStatus;

/**
 * Deleted variants, Part B — 409 {@code VARIANT_DELETED_IN_SHOPIFY} (EN + AR): receiving onto, printing labels for, or
 * adding to a transfer a piece of a variant deleted in Shopify (its stock could never sync). Scanning an existing piece
 * of such a variant keeps working everywhere else.
 */
public class VariantDeletedException extends ApiException {
    public VariantDeletedException() {
        super(VariantDeletion.BLOCKED_CODE, VariantDeletion.BLOCKED_EN, VariantDeletion.BLOCKED_AR, HttpStatus.CONFLICT);
    }
}
