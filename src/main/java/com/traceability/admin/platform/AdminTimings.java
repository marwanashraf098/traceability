package com.traceability.admin.platform;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Super admin A3p — query-group timings for the panel's cross-tenant reads. A per-thread accumulator: every
 * {@link #time} adds its elapsed milliseconds to its group ("merchants.tenant", "health.webhooks", …); the caller that
 * owns the unit of work (a page load, a snapshot run) {@link #drain}s it and logs one summary line. Log lines carry
 * group names, milliseconds and tenant ids only — never a tenant name, an owner contact or a customer field.
 */
public final class AdminTimings {

    private AdminTimings() {}

    private static final ThreadLocal<Map<String, long[]>> GROUPS = ThreadLocal.withInitial(LinkedHashMap::new);

    /** Runs {@code work} and adds its wall time to {@code group} (also when it throws). */
    public static <T> T time(String group, Supplier<T> work) {
        long t0 = System.nanoTime();
        try {
            return work.get();
        } finally {
            long[] v = GROUPS.get().computeIfAbsent(group, k -> new long[2]);
            v[0] += System.nanoTime() - t0;
            v[1]++;
        }
    }

    /** The groups timed on this thread since the last drain (ms, rounded), then clears them. */
    public static Map<String, Long> drain() {
        Map<String, Long> out = new LinkedHashMap<>();
        for (Map.Entry<String, long[]> e : GROUPS.get().entrySet()) out.put(e.getKey(), e.getValue()[0] / 1_000_000);
        GROUPS.get().clear();
        return out;
    }

    public static long ms(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
