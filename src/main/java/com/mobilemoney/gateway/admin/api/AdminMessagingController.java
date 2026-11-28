package com.mobilemoney.gateway.admin.api;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.messaging.MessagingChannel;
import com.mobilemoney.gateway.messaging.MessagingProvider;
import com.mobilemoney.gateway.messaging.MessagingSettings;
import com.mobilemoney.gateway.messaging.Notifications;

/**
 * Email and SMS under Settings: which provider each channel goes through (saved only once a test message reached
 * the admin), the history of changes, and the messages sent. Also served to the web UI under {@code /api/ui/admin}.
 */
@RestController
class AdminMessagingController {

    private static final int MAX_LIST = 500;

    record MessagingView(MessagingSettings.View email, MessagingSettings.View sms) {}

    /** {@code secret}: omit to keep the one in force (same provider). {@code testRecipient}: where the test goes. */
    record SaveRequest(@NotNull MessagingProvider provider, Map<String, String> settings, @Size(max = 500) String secret,
                       @Size(max = 254) String testRecipient) {}

    /** Without {@code provider}, tests what is in force. */
    record TestRequest(MessagingProvider provider, Map<String, String> settings, @Size(max = 500) String secret,
                       @NotBlank @Size(max = 254) String recipient) {}

    record TestResult(boolean sent, String providerMessageId) {}

    record NotificationList(List<Notifications.Notification> items) {}

    private final MessagingSettings settings;
    private final Notifications notifications;

    AdminMessagingController(MessagingSettings settings, Notifications notifications) {
        this.settings = settings;
        this.notifications = notifications;
    }

    @GetMapping({"/api/admin/messaging", "/api/ui/admin/messaging"})
    MessagingView get() {
        return new MessagingView(settings.view(MessagingChannel.EMAIL), settings.view(MessagingChannel.SMS));
    }

    /** Saves the channel's provider after a test message to {@code testRecipient}; 422 when it did not go. */
    @PutMapping({"/api/admin/messaging/{channel}", "/api/ui/admin/messaging/{channel}"})
    MessagingSettings.View save(@PathVariable MessagingChannel channel, @Valid @RequestBody SaveRequest req,
                                Principal who) {
        return settings.save(channel, new MessagingSettings.Candidate(req.provider(), req.settings(), req.secret()),
                req.testRecipient(), who.getName());
    }

    @PostMapping({"/api/admin/messaging/{channel}/test", "/api/ui/admin/messaging/{channel}/test"})
    TestResult test(@PathVariable MessagingChannel channel, @Valid @RequestBody TestRequest req) {
        MessagingSettings.Candidate c = req.provider() == null ? null
                : new MessagingSettings.Candidate(req.provider(), req.settings(), req.secret());
        return new TestResult(true, settings.test(channel, c, req.recipient()));
    }

    /** Back to the environment's provider. */
    @DeleteMapping({"/api/admin/messaging/{channel}", "/api/ui/admin/messaging/{channel}"})
    MessagingSettings.View reset(@PathVariable MessagingChannel channel, Principal who) {
        return settings.reset(channel, who.getName());
    }

    @GetMapping({"/api/admin/messaging/changes", "/api/ui/admin/messaging/changes"})
    List<MessagingSettings.Change> changes() {
        return settings.changes(100);
    }

    @GetMapping({"/api/admin/notifications", "/api/ui/admin/notifications"})
    NotificationList list(@RequestParam(required = false) Notifications.Status status,
                          @RequestParam(required = false) UUID merchantId,
                          @RequestParam(required = false) UUID invoiceId) {
        return new NotificationList(notifications.list(status, merchantId, invoiceId, MAX_LIST));
    }

    /** Sends a FAILED or SKIPPED message again (e.g. once a provider is set). */
    @PostMapping({"/api/admin/notifications/{id}/retry", "/api/ui/admin/notifications/{id}/retry"})
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void retry(@PathVariable long id) {
        if (!notifications.retry(id)) {
            throw new ApiException(ErrorCode.CONFLICT, "Only a FAILED or SKIPPED message with a recipient can be sent again");
        }
    }
}
