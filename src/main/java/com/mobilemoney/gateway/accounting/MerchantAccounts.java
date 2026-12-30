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
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.accounting.fineract.AccountingSetup.SavingsProduct;
import com.mobilemoney.gateway.merchant.MerchantCardsEnabled;
import com.mobilemoney.gateway.merchant.MerchantModeAssigned;

/**
 * Each merchant's accounts in Fineract (table {@code fineract_merchant_accounts}). A row is queued as PENDING in
 * the same transaction as the merchant change that needs it, and the opening job turns it OPEN once the Fineract
 * client and savings account exist. Works whether or not Fineract is enabled: without it, rows just wait.
 */
@Service
public class MerchantAccounts {

    private static final Logger log = LoggerFactory.getLogger(MerchantAccounts.class);
    private static final int MAX_ERROR = 500;

    public enum Status { PENDING, OPEN, FAILED }

    public record Row(long id, UUID merchantId, SavingsProduct product, Status status, Long fineractClientId,
                      Long fineractAccountId, String fineractAccountNo, int attempts, Instant nextAttemptAt,
                      String lastError, Instant createdAt, Instant openedAt, Long fineractBalance,
                      Instant balanceSyncedAt) {}

    private final JdbcClient jdbc;
    private final Clock clock;

    public MerchantAccounts(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** A new merchant, or one switching mode, needs the account its payments will post to. */
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void onModeAssigned(MerchantModeAssigned event) {
        queue(event.merchantId(), SavingsProduct.forMode(event.accountMode()));
    }

    /**
     * A merchant taking cards needs its card account, and the settlement account card money is released to, even
     * in DIRECT mode: card money is always aggregated (docs/accounting-design.md 10.2).
     */
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void onCardsEnabled(MerchantCardsEnabled event) {
        queue(event.merchantId(), SavingsProduct.MERCHANT_CARD);
        queue(event.merchantId(), SavingsProduct.MERCHANT_SETTLEMENT);
    }

    private void queue(UUID merchantId, SavingsProduct product) {
        Timestamp now = Timestamp.from(clock.instant());
        int queued = jdbc.sql("""
                        insert into fineract_merchant_accounts (merchant_id, product, status, next_attempt_at, created_at)
                        values (:merchantId, :product, 'PENDING', :now, :now)
                        on conflict (merchant_id, product) do nothing
                        """)
                .param("merchantId", merchantId)
                .param("product", product.name())
                .param("now", now)
                .update();
        if (queued == 1) {
            log.info("Queued Fineract {} account for merchant {}", product, merchantId);
        }
    }

    @Transactional(readOnly = true)
    public List<Row> forMerchant(UUID merchantId) {
        return jdbc.sql("select * from fineract_merchant_accounts where merchant_id = :m order by id")
                .param("m", merchantId)
                .query(MerchantAccounts::row)
                .list();
    }

    @Transactional(readOnly = true)
    public List<Row> due(int limit) {
        return jdbc.sql("""
                        select * from fineract_merchant_accounts
                        where status = 'PENDING' and next_attempt_at <= :now
                        order by next_attempt_at, id limit :limit
                        """)
                .param("now", Timestamp.from(clock.instant()))
                .param("limit", limit)
                .query(MerchantAccounts::row)
                .list();
    }

    @Transactional
    public void markOpen(long id, long clientId, long accountId, String accountNo) {
        jdbc.sql("""
                        update fineract_merchant_accounts
                        set status = 'OPEN', fineract_client_id = :client, fineract_account_id = :account,
                            fineract_account_no = :no, attempts = attempts + 1, last_error = null, opened_at = :now
                        where id = :id
                        """)
                .param("client", clientId)
                .param("account", accountId)
                .param("no", accountNo)
                .param("now", Timestamp.from(clock.instant()))
                .param("id", id)
                .update();
    }

    /** A failed attempt: retried at {@code nextAttemptAt}, or given up (FAILED) when that is null. */
    @Transactional
    public void markAttemptFailed(long id, String error, Instant nextAttemptAt) {
        jdbc.sql("""
                        update fineract_merchant_accounts
                        set status = :status, attempts = attempts + 1, last_error = :error,
                            next_attempt_at = coalesce(:next, next_attempt_at)
                        where id = :id
                        """)
                .param("status", nextAttemptAt == null ? Status.FAILED.name() : Status.PENDING.name())
                .param("error", truncate(error))
                .param("next", nextAttemptAt == null ? null : Timestamp.from(nextAttemptAt))
                .param("id", id)
                .update();
    }

    /** Stores the balance read from Fineract; {@code readAt} is taken before the read. */
    @Transactional
    public void recordBalance(long id, long balance, Instant readAt) {
        jdbc.sql("update fineract_merchant_accounts set fineract_balance = :b, balance_synced_at = :at where id = :id")
                .param("b", balance)
                .param("at", Timestamp.from(readAt))
                .param("id", id)
                .update();
    }

    /** Every OPEN account. */
    @Transactional(readOnly = true)
    public List<Row> open() {
        return jdbc.sql("select * from fineract_merchant_accounts where status = 'OPEN' order by id")
                .query(MerchantAccounts::row)
                .list();
    }

    /** OPEN accounts whose balance was never read, or not since {@code before}; the stalest first. */
    @Transactional(readOnly = true)
    public List<Row> staleBalances(Instant before, int limit) {
        return jdbc.sql("""
                        select * from fineract_merchant_accounts
                        where status = 'OPEN' and (balance_synced_at is null or balance_synced_at < :before)
                        order by balance_synced_at nulls first, id limit :limit
                        """)
                .param("before", Timestamp.from(before))
                .param("limit", limit)
                .query(MerchantAccounts::row)
                .list();
    }

    /** Makes a merchant's FAILED and PENDING accounts due now, with a fresh set of attempts. Returns how many. */
    @Transactional
    public int retry(UUID merchantId) {
        return jdbc.sql("""
                        update fineract_merchant_accounts
                        set status = 'PENDING', attempts = 0, next_attempt_at = :now
                        where merchant_id = :m and status in ('FAILED', 'PENDING')
                        """)
                .param("now", Timestamp.from(clock.instant()))
                .param("m", merchantId)
                .update();
    }

    private static String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() <= MAX_ERROR ? s : s.substring(0, MAX_ERROR);
    }

    private static Row row(ResultSet rs, int n) throws SQLException {
        Timestamp opened = rs.getTimestamp("opened_at");
        Timestamp synced = rs.getTimestamp("balance_synced_at");
        return new Row(rs.getLong("id"), rs.getObject("merchant_id", UUID.class),
                SavingsProduct.valueOf(rs.getString("product")), Status.valueOf(rs.getString("status")),
                (Long) rs.getObject("fineract_client_id"), (Long) rs.getObject("fineract_account_id"),
                rs.getString("fineract_account_no"), rs.getInt("attempts"),
                rs.getTimestamp("next_attempt_at").toInstant(), rs.getString("last_error"),
                rs.getTimestamp("created_at").toInstant(), opened == null ? null : opened.toInstant(),
                (Long) rs.getObject("fineract_balance"), synced == null ? null : synced.toInstant());
    }
}
