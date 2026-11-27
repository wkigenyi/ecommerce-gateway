package com.mobilemoney.gateway.accounting;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.accounting.AccountingEntries.Kind;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.PaymentChannel;
import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;
import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.common.id.Ids;

/**
 * Writing off what an overdrawn card account owes us and will not be recovered (docs/accounting-design.md 10.7):
 * after chargebacks larger than what was held, once the daily cover from the settlement account has taken what it
 * can. One admin asks (PENDING), another approves (with {@code gateway.settlement.require-second-approver}, as for
 * payouts) or rejects. Approval books a deposit to the card account with payment type "Card write-off": Dr 5900 bad
 * debts, Cr 1310 merchant card receivable. At most what is owed, checked when asked and again when approved.
 */
@Service
public class CardWriteOffs {

    private static final Logger log = LoggerFactory.getLogger(CardWriteOffs.class);

    public enum Status { PENDING, APPROVED, REJECTED }

    public record WriteOff(UUID id, UUID merchantId, long amount, String currency, String reason, Status status,
                           String bookingStatus, String requestedBy, Instant requestedAt, String decidedBy,
                           Instant decidedAt) {}

    private final JdbcClient jdbc;
    private final AccountingBookings bookings;
    private final CardReleases cardMoney;
    private final GatewayProperties props;
    private final Clock clock;

    public CardWriteOffs(JdbcClient jdbc, AccountingBookings bookings, CardReleases cardMoney,
                         GatewayProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.bookings = bookings;
        this.cardMoney = cardMoney;
        this.props = props;
        this.clock = clock;
    }

    @Transactional
    public WriteOff request(UUID merchantId, long amount, String reason, String by) {
        if (reason == null || reason.isBlank()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "reason is required");
        }
        CardReleases.Summary s = requireOwed(merchantId, amount);
        UUID id = Ids.newId();
        try {
            jdbc.sql("""
                            insert into card_write_offs (id, merchant_id, amount, currency, reason, status, requested_by,
                                                         requested_at)
                            values (:id, :m, :amount, :currency, :reason, 'PENDING', :by, :now)
                            """)
                    .param("id", id).param("m", merchantId).param("amount", amount).param("currency", s.currency())
                    .param("reason", reason.trim().length() > 500 ? reason.trim().substring(0, 500) : reason.trim())
                    .param("by", by).param("now", Timestamp.from(clock.instant()))
                    .update();
        } catch (DuplicateKeyException e) {
            throw new ApiException(ErrorCode.CONFLICT, "The merchant already has a write-off waiting for approval");
        }
        log.info("Card write-off {} of {} for merchant {} asked by {}", id, amount, merchantId, by);
        return byId(id);
    }

    @Transactional
    public WriteOff approve(UUID id, String by) {
        WriteOff w = lockPending(id);
        if (props.settlement().requireSecondApprover() && by.equals(w.requestedBy())) {
            throw new ApiException(ErrorCode.CONFLICT, "Another admin must approve a write-off you asked for");
        }
        requireOwed(w.merchantId(), w.amount());
        long booking = bookings.queueSingle("wo-" + AccountingBookings.shortId(id), Kind.CARD_WRITE_OFF,
                w.merchantId(), SavingsProduct.MERCHANT_CARD, w.amount(), 0, w.currency(),
                PaymentChannel.CARD_WRITE_OFF, "Write-off", cardMoney.today(), null);
        decide(id, Status.APPROVED, booking, by);
        log.info("Card write-off {} approved by {}", id, by);
        return byId(id);
    }

    @Transactional
    public WriteOff reject(UUID id, String by) {
        lockPending(id);
        decide(id, Status.REJECTED, null, by);
        return byId(id);
    }

    @Transactional(readOnly = true)
    public List<WriteOff> forMerchant(UUID merchantId) {
        return jdbc.sql(SELECT + " where w.merchant_id = :m order by w.requested_at desc")
                .param("m", merchantId).query(CardWriteOffs::row).list();
    }

    @Transactional(readOnly = true)
    public WriteOff byId(UUID id) {
        return jdbc.sql(SELECT + " where w.id = :id").param("id", id).query(CardWriteOffs::row).optional()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such write-off"));
    }

    private CardReleases.Summary requireOwed(UUID merchantId, long amount) {
        if (amount <= 0) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "amount must be more than 0");
        }
        CardReleases.Summary s = cardMoney.summary(merchantId, cardMoney.today());
        if (amount > s.owed()) {
            throw new ApiException(ErrorCode.CONFLICT, "The merchant owes " + s.owed() + " " + s.currency()
                    + " on its card account; a write-off cannot be more");
        }
        return s;
    }

    private WriteOff lockPending(UUID id) {
        String status = jdbc.sql("select status from card_write_offs where id = :id for update").param("id", id)
                .query(String.class).optional()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such write-off"));
        if (!Status.PENDING.name().equals(status)) {
            throw new ApiException(ErrorCode.CONFLICT, "The write-off is already " + status);
        }
        return byId(id);
    }

    private void decide(UUID id, Status status, Long booking, String by) {
        jdbc.sql("""
                        update card_write_offs set status = :status, booking_id = :booking, decided_by = :by,
                                                   decided_at = :now
                        where id = :id
                        """)
                .param("status", status.name()).param("booking", booking).param("by", by)
                .param("now", Timestamp.from(clock.instant())).param("id", id)
                .update();
    }

    private static final String SELECT = """
            select w.*, b.status as booking_status from card_write_offs w
            left join accounting_bookings b on b.id = w.booking_id
            """;

    private static WriteOff row(ResultSet rs, int n) throws SQLException {
        Timestamp decided = rs.getTimestamp("decided_at");
        return new WriteOff(rs.getObject("id", UUID.class), rs.getObject("merchant_id", UUID.class),
                rs.getLong("amount"), rs.getString("currency"), rs.getString("reason"),
                Status.valueOf(rs.getString("status")), rs.getString("booking_status"), rs.getString("requested_by"),
                rs.getTimestamp("requested_at").toInstant(), rs.getString("decided_by"),
                decided == null ? null : decided.toInstant());
    }
}
