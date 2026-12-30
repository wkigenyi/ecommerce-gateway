package com.mobilemoney.gateway.payment;

import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;

import com.mobilemoney.gateway.accounting.BookedPayments;
import com.mobilemoney.gateway.billing.MerchantBilling;
import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.merchant.Merchant;
import com.mobilemoney.gateway.merchant.MerchantService;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.security.MerchantPrincipal;

/**
 * What a merchant's key can do now, so that its shop need not guess: the ways to pay, their currencies and amount
 * limits. It asks the same code that accepts or refuses a payment, so the two cannot disagree.
 */
@Service
public class MerchantCapabilities {

    private static final List<ProviderCode> NETWORKS = List.of(ProviderCode.MTN, ProviderCode.AIRTEL);

    /** Whole units of the currency, both ends included. */
    public record Limit(String currency, long minAmount, long maxAmount) {}

    public record Network(ProviderCode network, boolean available) {}

    /**
     * @param unavailableCode the error a payment would be refused with, when not available
     * @param networks        for mobile money only
     */
    public record Method(PaymentMethod method, boolean available, ErrorCode unavailableCode, String unavailableReason,
                         List<Limit> limits, List<Network> networks) {}

    private record Problem(ErrorCode code, String reason) {}

    private final MerchantService merchants;
    private final PaymentService payments;
    private final CardPaymentService cards;
    private final ProviderSelector networks;
    private final MerchantBilling billing;
    private final GatewayProperties props;
    private final BookedPayments booked;

    public MerchantCapabilities(MerchantService merchants, PaymentService payments, CardPaymentService cards,
                                ProviderSelector networks, MerchantBilling billing, GatewayProperties props,
                                BookedPayments booked) {
        this.booked = booked;
        this.merchants = merchants;
        this.payments = payments;
        this.cards = cards;
        this.networks = networks;
        this.billing = billing;
        this.props = props;
    }

    /** Every method the gateway knows, available or not, in a fixed order. */
    public List<Method> methods(MerchantPrincipal principal) {
        Merchant merchant = merchants.get(principal.merchantId());
        Problem blocked = !booked.billingApplies(principal.environment()) ? null
                : billing.blockedReason(merchant.getId()).map(reason -> new Problem(ErrorCode.BILLING_BLOCKED,
                        "New " + principal.environment() + " payments are blocked: " + reason)).orElse(null);

        List<Network> offered = NETWORKS.stream().map(n -> new Network(n, problem(() -> networks.select(
                merchant.getId(), merchant.getAccountMode(), principal.environment(), n)) == null)).toList();
        Problem noNetwork = offered.stream().anyMatch(Network::available) ? null
                : new Problem(ErrorCode.PROVIDER_UNAVAILABLE, "No mobile money network is set up for this account");
        Problem noCards = problem(() -> cards.requireAvailable(merchant, principal.environment()));
        return List.of(
                method(PaymentMethod.MOBILE_MONEY, payments.limits(merchant), offered, blocked, noNetwork),
                method(PaymentMethod.CARD, cards.limits(merchant), null, blocked, noCards));
    }

    private Method method(PaymentMethod method, AmountLimits range, List<Network> offered, Problem... problems) {
        // A merchant's own maximum can be below the platform's minimum: then no amount is accepted.
        Problem noAmount = range.min() <= range.max() ? null : new Problem(ErrorCode.AMOUNT_LIMIT_EXCEEDED,
                "This account's maximum is below the minimum payment");
        Problem first = Stream.concat(Stream.of(problems), Stream.ofNullable(noAmount))
                .filter(Objects::nonNull).findFirst().orElse(null);
        List<Limit> limits = noAmount != null ? List.of()
                : List.of(new Limit(props.payments().currency(), range.min(), range.max()));
        return new Method(method, first == null, first == null ? null : first.code(),
                first == null ? null : first.reason(), limits, offered);
    }

    private static Problem problem(Runnable check) {
        try {
            check.run();
            return null;
        } catch (ApiException e) {
            return new Problem(e.code(), e.getMessage());
        }
    }
}
