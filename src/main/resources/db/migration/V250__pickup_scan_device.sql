-- ============================================================
-- V250 — P1: which device a pickup scan came from.
--
-- The phone scanner now feeds Pickups (the hand-over of parcels to the courier). A waybill
-- scanned on a paired phone is recorded as 'phone', a keyboard / HID scan as 'hardware'.
-- Decided server-side only — the scan endpoint marks a scan 'phone' when the request names a
-- relay event that belongs to the caller's own live pairing, in this tenant, for the same code
-- (PhoneScanSource); a client-sent "source" is never trusted. Same shape as V141's
-- stock_take_scans.scan_device. The close copies a phone scan's marker into the
-- handed_to_courier piece events' metadata.
--
-- Existing rows are hardware scans by definition. pickup_shipments already has RLS (V1).
-- ============================================================

ALTER TABLE pickup_shipments ADD COLUMN scan_device text NOT NULL DEFAULT 'hardware'
    CHECK (scan_device IN ('hardware', 'phone'));
