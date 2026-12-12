package com.traceability.admin.snapshot;

import com.traceability.admin.merchants.MerchantFacts;
import com.traceability.admin.search.IdentifierDetector;
import com.traceability.admin.search.Masking;
import com.traceability.integrations.shopify.ShopDomainNormalizer;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Super admin A3p — what the panel shows that must NOT be stored in {@code admin_tenant_snapshot}: the owner's masked
 * e-mail / phone, the duplicate-hint keys and the Shopify shop domains. Held in this process's memory only, filled by
 * the snapshot job whenever it reads a tenant (and once per process for every tenant — the job's identity pass), lost on
 * restart. The raw owner e-mail / phone never stay here: they are masked ({@link Masking}) and HMAC'd with a key made at
 * startup and never stored (the same scheme as A3a's duplicate hints) the moment they arrive.
 */
@Component
public class TenantDirectory {

    /** One tenant: masked owner contact, duplicate keys (hmac → "email" | "phone" | "shop"), store id → shop domain. */
    public record Entry(UUID ownerUserId, String maskedEmail, String maskedPhone, Map<String, String> dupKeys,
                        Map<UUID, String> shopDomains) {}

    private final Map<UUID, Entry> entries = new ConcurrentHashMap<>();
    private final byte[] dupKey = new byte[32];

    public TenantDirectory() {
        new SecureRandom().nextBytes(dupKey);
    }

    public void put(UUID tenantId, UUID ownerUserId, String ownerEmail, String ownerPhone,
                    List<MerchantFacts.Store> stores) {
        Map<String, String> keys = new LinkedHashMap<>();
        String email = ownerEmail == null ? null : ownerEmail.strip().toLowerCase(Locale.ROOT);
        if (email != null && !email.isEmpty()) keys.put(hmac("email:" + email), "email");
        String phone = ownerPhone == null ? null : IdentifierDetector.canonicalPhone(ownerPhone.replaceAll("\\s+", ""));
        if (phone != null) keys.put(hmac("phone:" + phone), "phone");
        Map<UUID, String> domains = new LinkedHashMap<>();
        for (MerchantFacts.Store st : stores) {
            String d = shop(st.shopDomain());
            if (d != null) keys.put(hmac("shop:" + d), "shop");
            if (st.id() != null) domains.put(st.id(), st.shopDomain());
        }
        entries.put(tenantId, new Entry(ownerUserId, Masking.email(ownerEmail), Masking.phone(ownerPhone),
                Map.copyOf(keys), domains));
    }

    /** A4a: a purged tenant leaves the directory at once (it would otherwise stay until the next identity pass). */
    public void remove(UUID tenantId) {
        entries.remove(tenantId);
    }

    public Entry get(UUID tenantId) {
        return entries.get(tenantId);
    }

    public boolean has(UUID tenantId) {
        return entries.containsKey(tenantId);
    }

    public Map<UUID, Entry> all() {
        return Map.copyOf(entries);
    }

    public void retainOnly(Set<UUID> tenants) {
        entries.keySet().retainAll(tenants);
    }

    public String shopDomain(UUID tenantId, UUID storeId) {
        Entry e = entries.get(tenantId);
        return e == null || storeId == null ? null : e.shopDomains().get(storeId);
    }

    void clear() {
        entries.clear();
    }

    private String hmac(String v) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(dupKey, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(v.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String shop(String raw) {
        try {
            return ShopDomainNormalizer.normalize(raw).shopDomain();
        } catch (ShopDomainNormalizer.NotShopifyAddress e) {
            return raw == null || raw.isBlank() ? null : raw.strip().toLowerCase(Locale.ROOT);
        }
    }
}
