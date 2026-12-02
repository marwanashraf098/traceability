package com.traceability.billing.kashier;

import java.net.URI;

/** Test helper: a real {@link KashierClient} pointed at a local stub server (the package-private constructor). */
public final class KashierTestClients {

    private KashierTestClients() {}

    public static KashierClient against(KashierConfig config, URI base) {
        return new KashierClient(config, base, base);
    }
}
