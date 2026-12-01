---
id: alerts-packing
topic: alerts
title: Packing alerts
roles: [owner, manager]
related: [set-aside, cancelled-after-print, unpack-after-edit, alerts-cancelled-orders]
alerts: [guided_unpack, pack_set_aside, pack_cancelled_after_print, blocked_customer, shopify_edit_conflict, repack_needed, shipped_outside_traced, closed_exchange_replacement_live]
screens: [/exceptions, /fulfill]
video:
---
These alerts come from **Pick & Pack**: an order that changed or was cancelled after packing started, an order a packer set aside, or an order held for a blocked customer. Each one tells you what physical step is needed before the order can go out.

## Unpack Required

The order was cancelled, but its pieces are already packed. Open the order (**Go →**) and unpack the pieces so they go back into stock. This alert has no **Resolve** button: it clears by itself once the pieces are unpacked and back in stock.

## Set Aside While Packing

A packer set the order aside during a waybill session and gave a reason: piece missing on the shelf, damaged piece, waybill damaged or unreadable, or another reason. Sort out the problem (find or replace the piece, reprint the waybill), and the order can be packed again. The alert clears when the order is packed or cancelled; you can also resolve it.

## Cancelled After Print

The order was cancelled after its waybill was printed in a batch. The printed label must not be packed or handed to the courier. Find the printed waybill, throw it away, then **Resolve** the alert to mark it discarded.

## On Hold

The order is on hold because the customer matches your blocklist, the order came in with a product Traced doesn't have in its catalog, or someone pressed **Hold order**; the reason is shown. Decide from the alert: **Release (ship anyway)** lets it continue to packing, **Cancel order** cancels it.

## Edited In Shopify After Packing

The order's items were changed in Shopify while it was in Pick & Pack, before it was packed. Pack it against what the customer ordered now. The alert clears once the order is packed (if the box then doesn't match the order, **Repack Needed** takes over), when the order is cancelled, or when you resolve it.

## Repack Needed · Changed In Shopify

The order was changed in Shopify after it was packed, and what's in the box no longer matches it. The alert shows the change, for example "Box has: Raw Denim - 36 ×1 · Order now: Raw Denim - 38 ×1". Open Pick & Pack (**Go →**), choose **Unpack**, then pack the order again. Until then it can't leave: the pickup scan, Schedule pickup and the self-pickup counter refuse it. This alert has no **Resolve** button: it clears by itself once the box matches the order again, the edit is undone in Shopify, or the parcel leaves.

## Shipped Outside Traced

Pieces were scanned for this order in Pick & Pack, but the order was never completed there: it shipped another way (the Bosta app made the waybill and Shopify marked it fulfilled). Traced still holds the pieces, so they are missing from your stock and from the returns portal. Open the order (**Go →**) and choose **Shipped outside Traced**: the pieces are marked as with the courier (or delivered, if the courier says so), like any shipped order. Nothing changes in Shopify. The alert clears once the pieces are moved.

## Closed Exchange — Replacement Still Live

An exchange request was closed (or combined into another request), but its replacement order had already been packed or handed to the courier, so Traced didn't cancel it. If the parcel is still in your warehouse, open the order (**Go →**) and unpack it, then open the request in **Returns & exchanges** and choose **Cancel replacement order**. If the courier already has it, ask the courier to bring it back. The alert clears once the replacement order is cancelled.
