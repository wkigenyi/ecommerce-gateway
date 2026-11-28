package com.mobilemoney.gateway.billing;

import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.msisdn.Msisdn;
import com.mobilemoney.gateway.messaging.MessagingChannel;
import com.mobilemoney.gateway.messaging.MessagingProperties;
import com.mobilemoney.gateway.messaging.Notifications;

/**
 * Reminds DIRECT merchants of unpaid invoices, by email and SMS to their billing contacts, at each stage once:
 *
 * <ul>
 *   <li>{@code BEFORE_DUE}: {@code gateway.messaging.reminders.days-before} days before the due date (default 3);</li>
 *   <li>{@code DUE}: on the due date;</li>
 *   <li>{@code OVERDUE}: the day after it;</li>
 *   <li>{@code FINAL}: on the last day of grace, with the date new payments stop;</li>
 *   <li>{@code BLOCKED}: the day after, when they have.</li>
 * </ul>
 * Each day (08:00 Kampala) an invoice gets the latest stage it has reached, if that one has not been sent, so a
 * day the job did not run sends one reminder, not several. Paid invoices get none.
 */
@Service
public class InvoiceReminders {

    private static final Logger log = LoggerFactory.getLogger(InvoiceReminders.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);

    public enum Stage { BEFORE_DUE, DUE, OVERDUE, FINAL, BLOCKED }

    public record Contacts(String email, String phone) {}

    private record Unpaid(UUID id, String number, UUID merchantId, String merchantName, String currency, long due,
                          LocalDate dueOn, LocalDate graceUntil, String email, String phone) {}

    private final JdbcClient jdbc;
    private final Invoices invoices;
    private final Notifications notifications;
    private final MessagingProperties props;

    public InvoiceReminders(JdbcClient jdbc, Invoices invoices, Notifications notifications,
                            MessagingProperties props) {
        this.jdbc = jdbc;
        this.invoices = invoices;
        this.notifications = notifications;
        this.props = props;
    }

    @Scheduled(cron = "0 0 8 * * *", zone = "Africa/Kampala")
    @SchedulerLock(name = "invoice-reminders", lockAtMostFor = "30m")
    public void scheduled() {
        log.info("Queued {} invoice reminder(s)", run());
    }

    /** Queues today's reminders; returns how many messages were queued. */
    @Transactional
    public int run() {
        LocalDate today = invoices.today();
        List<Unpaid> unpaid = jdbc.sql("""
                        select i.id, i.number, i.merchant_id, m.name, i.currency, i.total - i.amount_paid as due,
                               i.due_on, i.grace_until, b.contact_email, b.contact_phone
                        from invoices i
                        join merchants m on m.id = i.merchant_id
                        left join merchant_billing b on b.merchant_id = i.merchant_id
                        where i.status = 'ISSUED' and i.total > i.amount_paid
                        order by i.due_on
                        """)
                .query((rs, n) -> new Unpaid(rs.getObject("id", UUID.class), rs.getString("number"),
                        rs.getObject("merchant_id", UUID.class), rs.getString("name"), rs.getString("currency"),
                        rs.getLong("due"), rs.getDate("due_on").toLocalDate(), rs.getDate("grace_until").toLocalDate(),
                        rs.getString("contact_email"), rs.getString("contact_phone")))
                .list();
        int queued = 0;
        for (Unpaid u : unpaid) {
            Stage stage = stage(u.dueOn(), u.graceUntil(), today, props.reminderDaysBefore());
            if (stage == null) {
                continue;
            }
            for (MessagingChannel channel : MessagingChannel.values()) {
                String key = "invoice-reminder:" + u.id() + ":" + stage + ":" + channel;
                boolean email = channel == MessagingChannel.EMAIL;
                if (notifications.queue(new Notifications.NewMessage(channel, "INVOICE_REMINDER", key, u.merchantId(),
                        u.id(), email ? u.email() : u.phone(), email ? subject(u, stage) : null,
                        email ? email(u, stage) : sms(u, stage)))) {
                    queued++;
                }
            }
        }
        return queued;
    }

    /** The latest stage reached on {@code today}, or null before the first. */
    public static Stage stage(LocalDate dueOn, LocalDate graceUntil, LocalDate today, int daysBefore) {
        if (today.isAfter(graceUntil)) {
            return Stage.BLOCKED;
        }
        if (!today.isBefore(graceUntil) && graceUntil.isAfter(dueOn)) {
            return Stage.FINAL;
        }
        if (today.isAfter(dueOn)) {
            return Stage.OVERDUE;
        }
        if (today.equals(dueOn)) {
            return Stage.DUE;
        }
        return today.isBefore(dueOn.minusDays(daysBefore)) ? null : Stage.BEFORE_DUE;
    }

    private static String subject(Unpaid u, Stage s) {
        String amount = money(u);
        return switch (s) {
            case BEFORE_DUE -> "Invoice " + u.number() + ": " + amount + " due " + DAY.format(u.dueOn());
            case DUE -> "Invoice " + u.number() + ": " + amount + " is due today";
            case OVERDUE -> "Invoice " + u.number() + " is overdue: " + amount;
            case FINAL -> "Last day to pay invoice " + u.number() + " before payments stop";
            case BLOCKED -> "New payments are stopped: invoice " + u.number() + " is unpaid";
        };
    }

    private static String email(Unpaid u, Stage s) {
        String amount = money(u);
        String lead = switch (s) {
            case BEFORE_DUE -> "This is a reminder that invoice " + u.number() + " for " + amount + " is due on "
                    + DAY.format(u.dueOn()) + ".";
            case DUE -> "Invoice " + u.number() + " for " + amount + " is due today.";
            case OVERDUE -> "Invoice " + u.number() + " for " + amount + " was due on " + DAY.format(u.dueOn())
                    + " and is not paid yet. Please pay it by " + DAY.format(u.graceUntil())
                    + "; after that, new payments through the gateway stop until it is paid.";
            case FINAL -> "Today is the last day to pay invoice " + u.number() + " (" + amount + "). From tomorrow, new "
                    + "payments through the gateway stop until it is paid.";
            case BLOCKED -> "Invoice " + u.number() + " (" + amount + ") is unpaid, so new payments through the gateway "
                    + "have stopped. Payments already started still finish. They start again as soon as the invoice "
                    + "is paid.";
        };
        return "Dear " + u.merchantName() + ",\n\n" + lead + "\n\nThe invoice and how to pay it are in your merchant "
                + "portal. If you have already paid, thank you: please ignore this message.\n";
    }

    private static String sms(Unpaid u, Stage s) {
        String amount = money(u);
        return switch (s) {
            case BEFORE_DUE -> "Reminder: invoice " + u.number() + " for " + amount + " is due " + DAY.format(u.dueOn())
                    + ". See your merchant portal.";
            case DUE -> "Invoice " + u.number() + " for " + amount + " is due today. See your merchant portal.";
            case OVERDUE -> "Invoice " + u.number() + " (" + amount + ") is overdue. Pay by "
                    + DAY.format(u.graceUntil()) + " to keep taking payments.";
            case FINAL -> "Last day to pay invoice " + u.number() + " (" + amount
                    + "). New payments stop tomorrow if unpaid.";
            case BLOCKED -> "New payments are stopped: invoice " + u.number() + " (" + amount
                    + ") is unpaid. They resume once it is paid.";
        };
    }

    private static String money(Unpaid u) {
        return u.currency() + " " + NumberFormat.getIntegerInstance(Locale.ENGLISH).format(u.due());
    }

    // --- billing contacts ---

    @Transactional(readOnly = true)
    public Contacts contacts(UUID merchantId) {
        return jdbc.sql("select contact_email, contact_phone from merchant_billing where merchant_id = :m")
                .param("m", merchantId)
                .query((rs, n) -> new Contacts(rs.getString("contact_email"), rs.getString("contact_phone")))
                .optional().orElse(new Contacts(null, null));
    }

    /** Blank clears one. The phone is a Ugandan mobile number, stored as 256XXXXXXXXX. */
    @Transactional
    public Contacts setContacts(UUID merchantId, String email, String phone) {
        String e = email == null || email.isBlank() ? null : email.trim();
        if (e != null && (e.length() > 254 || !e.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+"))) {
            throw ApiException.invalidField("email", "must be an email address");
        }
        String p = null;
        if (phone != null && !phone.isBlank()) {
            try {
                p = Msisdn.parse(phone).value();
            } catch (ApiException ex) {
                throw ApiException.invalidField("phone", "must be a mobile number");
            }
        }
        jdbc.sql("""
                        insert into merchant_billing (merchant_id, contact_email, contact_phone, updated_at)
                        values (:m, :e, :p, now())
                        on conflict (merchant_id) do update set contact_email = excluded.contact_email,
                            contact_phone = excluded.contact_phone, updated_at = excluded.updated_at
                        """)
                .param("m", merchantId).param("e", e).param("p", p).update();
        return contacts(merchantId);
    }
}
