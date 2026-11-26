package com.mobilemoney.gateway.payment;

/** How the payer pays. */
public enum PaymentMethod {
    /** A request-to-pay prompt on the payer's phone (MTN MoMo, Airtel Money). */
    MOBILE_MONEY,
    /** A card, entered on a card processor's hosted page. Started from a checkout session only. */
    CARD
}
