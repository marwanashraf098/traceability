package com.traceability.inventory;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Unpack-order S2 — "Packed, not picked up" on Pick &amp; Pack (both packing modes). Every signed-in role reads
 * it (workers look for a packed parcel too); unpacking is owner / manager only (FulfillController).
 */
@RestController
@RequestMapping("/api/v1/fulfill")
public class PackedOrderController {

    private final PackedOrderService svc;

    public PackedOrderController(PackedOrderService svc) {
        this.svc = svc;
    }

    @GetMapping("/packed")
    @PreAuthorize("isAuthenticated()")
    public List<PackedOrderService.PackedOrderRow> packed(@RequestParam(name = "q", required = false) String q) {
        return svc.list(FulfillSearch.parse(q));
    }

    /**
     * Pick &amp; Pack banner (ClickUp 123ru7v2cc2): the tenant's packed orders that were changed in Shopify and need
     * repacking — count + list with the change. Every role that opens Pick &amp; Pack. RLS scopes it.
     */
    @GetMapping("/repack-needed")
    @PreAuthorize("isAuthenticated()")
    public RepackNeeded.Summary repackNeeded() {
        return svc.repackNeeded();
    }
}
