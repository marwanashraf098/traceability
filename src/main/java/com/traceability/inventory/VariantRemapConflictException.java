package com.traceability.inventory;

/** {@link InventoryLedger#remapVariant} refused: the piece or the variants are not what the remap expected. */
public class VariantRemapConflictException extends RuntimeException {
    public VariantRemapConflictException(String message) {
        super(message);
    }
}
