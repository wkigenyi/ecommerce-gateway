# 0003: Refunds from the shop

From: inventree-ui (merchant `inventree-shop`) · Date: 2026-11-28 · Status: requested
Raised with gap 6 of `docs/Ecommerce module gaps handover.md`

## Why

An order can be paid twice (a card payment finished after the customer paid by mobile money), or paid after its
sale was cancelled. Today the order is flagged *to be refunded* and the refund happens outside the system. We
want to refund from the order, through the gateway.

## What we need

- An API call to refund a payment of ours, whole or in part, safe to retry after a timeout.
- A way to see a payment's refunds and what is left to refund, so the order can show it.
- Card first. Mobile money too if the gateway can, or a clear answer that it can't.
