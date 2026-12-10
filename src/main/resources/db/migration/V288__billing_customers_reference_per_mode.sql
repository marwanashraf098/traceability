-- Prod 2026-12-09 23:58 Cairo: the first LIVE checkout of a tenant that had paid in TEST answered 500.
-- CustomerReferences.forTenant is one reference per tenant ("trcc-" + base32(tenant)), the same in both modes, but
-- V251 made customer_reference unique across modes. The live INSERT hit billing_customers_reference_key,
-- ON CONFLICT DO NOTHING swallowed it, and the read that followed found no live row
-- ("Incorrect result size: expected 1, actual 0"). Kashier's test and live are separate accounts, so the same
-- reference in both is correct. Unique per mode instead: still one tenant per reference within a mode.
ALTER TABLE billing_customers DROP CONSTRAINT billing_customers_reference_key;
ALTER TABLE billing_customers ADD CONSTRAINT billing_customers_mode_reference_key UNIQUE (mode, customer_reference);
