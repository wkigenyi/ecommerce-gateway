package com.mobilemoney.gateway.provider.card.flutterwave;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.mobilemoney.gateway.accounting.CardDisputes;
import com.mobilemoney.gateway.accounting.CardSettlements;
import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.provider.ProviderCredentials;
import com.mobilemoney.gateway.provider.ProviderException;

/**
 * Brings Flutterwave's side into the gateway every night, from the LIVE account: its settlements (recorded with
 * {@link CardSettlements}, as an admin would) and its chargebacks (opened and resolved with {@link CardDisputes}).
 * Each is matched by Flutterwave's own id, so running again records nothing twice.
 *
 * <ul>
 *   <li>A settlement is taken once Flutterwave has paid it out ({@code processed_date}). Each transaction is a line
 *       with its fee = what it charged less what it settled; the deductions are the settlement's refunds and
 *       chargebacks, and whatever else makes up the difference to its net (stamp duty, chargeback fees) as
 *       chargeback fees. A settlement that does not add up is left for an admin, and logged.</li>
 *   <li>A chargeback Flutterwave raised (initiated, or declined: contested and still open) is opened here; one it
 *       closed (won, lost, accepted) is resolved the same way.</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(name = "gateway.providers.flutterwave.enabled", havingValue = "true")
public class FlutterwaveSync {

    private static final Logger log = LoggerFactory.getLogger(FlutterwaveSync.class);
    static final String BY = "flutterwave-sync";
    private static final int SETTLEMENT_DAYS = 7;
    private static final int CHARGEBACK_DAYS = 60;
    private static final int MAX_PAGES = 20;

    public record Result(int settlementsRecorded, int settlementsLeft, int disputesOpened, int disputesResolved) {}

    private final FlutterwaveCardProcessor flutterwave;
    private final CardSettlements settlements;
    private final CardDisputes disputes;
    private final JdbcClient jdbc;
    private final GatewayProperties props;
    private final Clock clock;

    public FlutterwaveSync(FlutterwaveCardProcessor flutterwave, CardSettlements settlements, CardDisputes disputes,
                           JdbcClient jdbc, GatewayProperties props, Clock clock) {
        this.flutterwave = flutterwave;
        this.settlements = settlements;
        this.disputes = disputes;
        this.jdbc = jdbc;
        this.props = props;
        this.clock = clock;
    }

    @Scheduled(cron = "0 30 2 * * *", zone = "Africa/Kampala")
    @SchedulerLock(name = "flutterwave-sync", lockAtMostFor = "30m")
    public void nightly() {
        if (!props.providers().flutterwave().settlementSync()) {
            return;
        }
        try {
            Result r = run();
            log.info("Flutterwave sync: {} settlement(s) recorded, {} left for an admin, {} dispute(s) opened, {} resolved",
                    r.settlementsRecorded(), r.settlementsLeft(), r.disputesOpened(), r.disputesResolved());
        } catch (RuntimeException e) {
            log.error("Flutterwave sync failed; it runs again tomorrow", e);
        }
    }

    public Result run() {
        Optional<ProviderCredentials> live = flutterwave.platformCredentials(ApiEnvironment.LIVE);
        if (live.isEmpty()) {
            return new Result(0, 0, 0, 0);
        }
        LocalDate today = LocalDate.now(clock.withZone(ZoneId.of("Africa/Kampala")));
        int[] s = syncSettlements(today, live.get());
        int[] d = syncChargebacks(today, live.get());
        return new Result(s[0], s[1], d[0], d[1]);
    }

    private int[] syncSettlements(LocalDate today, ProviderCredentials creds) {
        int recorded = 0;
        int left = 0;
        for (int page = 1; page <= MAX_PAGES; page++) {
            List<FlutterwaveCardProcessor.Settlement> found = flutterwave.settlements(today.minusDays(SETTLEMENT_DAYS),
                    today, page, creds);
            for (FlutterwaveCardProcessor.Settlement listed : found) {
                if (listed.processedOn() == null || known(listed.id())) {
                    continue;
                }
                try {
                    settlements.record(ProviderCode.FLUTTERWAVE, toNew(flutterwave.settlement(listed.id(), creds)), BY);
                    recorded++;
                } catch (ApiException | ProviderException e) {
                    left++;
                    log.error("Flutterwave settlement {} not recorded, for an admin to record: {}", listed.id(),
                            e.getMessage());
                }
            }
            if (found.isEmpty()) {
                break;
            }
        }
        return new int[] {recorded, left};
    }

    static CardSettlements.NewSettlement toNew(FlutterwaveCardProcessor.Settlement s) {
        List<CardSettlements.NewLine> lines = new ArrayList<>();
        long gross = 0;
        long fees = 0;
        for (FlutterwaveCardProcessor.SettlementTransaction t : s.transactions()) {
            long fee = Math.max(0, t.chargedAmount() - t.settlementAmount());
            lines.add(new CardSettlements.NewLine(t.txRef(), t.id(), t.chargedAmount(), fee));
            gross += t.chargedAmount();
            fees += fee;
        }
        // What else Flutterwave kept (stamp duty, chargeback fees), so that the settlement adds up to its net.
        long other = gross - fees - s.refund() - s.chargeback() - s.netAmount();
        return new CardSettlements.NewSettlement(s.id(), s.processedOn(), s.currency(), lines, Math.max(other, 0),
                s.refund(), s.chargeback(), s.netAmount(), s.bankReference(), null);
    }

    private boolean known(String settlementId) {
        return jdbc.sql("""
                        select count(*) from card_settlements
                        where processor = 'FLUTTERWAVE' and processor_settlement_id = :id
                        """)
                .param("id", settlementId).query(Long.class).single() > 0;
    }

    private int[] syncChargebacks(LocalDate today, ProviderCredentials creds) {
        int opened = 0;
        int resolved = 0;
        for (int page = 1; page <= MAX_PAGES; page++) {
            List<FlutterwaveCardProcessor.Chargeback> found = flutterwave.chargebacks(today.minusDays(CHARGEBACK_DAYS),
                    today, page, creds);
            for (FlutterwaveCardProcessor.Chargeback c : found) {
                try {
                    int[] r = apply(c);
                    opened += r[0];
                    resolved += r[1];
                } catch (ApiException e) {
                    log.error("Flutterwave chargeback {} on {} not applied: {}", c.id(), c.txRef(), e.getMessage());
                }
            }
            if (found.isEmpty()) {
                break;
            }
        }
        return new int[] {opened, resolved};
    }

    /** Returns {opened, resolved}. */
    private int[] apply(FlutterwaveCardProcessor.Chargeback c) {
        UUID payment = jdbc.sql("""
                        select id from payments
                        where provider = 'FLUTTERWAVE' and method = 'CARD' and provider_ref = :ref
                        """)
                .param("ref", c.txRef()).query(UUID.class).optional().orElse(null);
        if (payment == null) {
            log.warn("Flutterwave chargeback {} is for {}, which is not a gateway payment", c.id(), c.txRef());
            return new int[] {0, 0};
        }
        String reference = "FLW-CB-" + c.id();
        Optional<CardDisputes.Dispute> existing = disputes.byProcessorReference(payment, reference);
        CardDisputes.DisputeStatus outcome = switch (c.status()) {
            case "won" -> CardDisputes.DisputeStatus.WON;
            case "lost" -> CardDisputes.DisputeStatus.LOST;
            case "accepted" -> CardDisputes.DisputeStatus.ACCEPTED;
            default -> null; // initiated, declined (contested): still open
        };
        int opened = 0;
        CardDisputes.Dispute d;
        if (existing.isEmpty()) {
            d = disputes.open(payment, c.amount(), null, c.comment() == null ? "Chargeback" : c.comment(), reference,
                    c.dueDate(), BY);
            opened = 1;
        } else {
            d = existing.get();
        }
        if (outcome != null && d.status() == CardDisputes.DisputeStatus.OPEN) {
            disputes.resolve(d.id(), outcome, "Flutterwave: " + c.status(), BY);
            return new int[] {opened, 1};
        }
        return new int[] {opened, 0};
    }

    /** Accepts or declines a dispute's chargeback at Flutterwave; accepting resolves it here as ACCEPTED. */
    public CardDisputes.Dispute respond(UUID disputeId, boolean accept, String comment, String by) {
        CardDisputes.Dispute d = disputes.disputeById(disputeId);
        if (d.status() != CardDisputes.DisputeStatus.OPEN) {
            throw new ApiException(ErrorCode.CONFLICT, "The dispute is already " + d.status());
        }
        String ref = d.processorReference();
        if (ref == null || !ref.startsWith("FLW-CB-")) {
            throw new ApiException(ErrorCode.CONFLICT, "This dispute did not come from Flutterwave; answer it on the dashboard");
        }
        ProviderCredentials creds = flutterwave.platformCredentials(ApiEnvironment.LIVE).orElseThrow(() ->
                new ApiException(ErrorCode.PROVIDER_NOT_CONFIGURED, "Flutterwave LIVE keys are not configured"));
        try {
            flutterwave.respondToChargeback(ref.substring("FLW-CB-".length()), accept, comment, creds);
        } catch (ProviderException e) {
            throw new ApiException(e.kind() == ProviderException.Kind.UNAVAILABLE ? ErrorCode.PROVIDER_UNAVAILABLE
                    : ErrorCode.PROVIDER_REJECTED, e.getMessage());
        }
        return accept ? disputes.resolve(disputeId, CardDisputes.DisputeStatus.ACCEPTED, comment, by)
                : disputes.disputeById(disputeId);
    }
}
