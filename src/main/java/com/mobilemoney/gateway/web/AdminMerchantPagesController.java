package com.mobilemoney.gateway.web;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.ledger.LedgerService;
import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.merchant.ApiKeyService;
import com.mobilemoney.gateway.merchant.Merchant;
import com.mobilemoney.gateway.merchant.MerchantService;
import com.mobilemoney.gateway.merchant.MerchantStatus;
import com.mobilemoney.gateway.merchant.ProviderCredentialService;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;
import com.mobilemoney.gateway.web.DashboardQueries.PaymentFilter;

/** Admin merchant management: onboarding, settings, API keys, DIRECT-mode credentials and portal users. */
@Controller
@RequestMapping("/admin/merchants")
class AdminMerchantPagesController {

    private final MerchantService merchants;
    private final ApiKeyService apiKeys;
    private final ProviderCredentialService credentials;
    private final UserService users;
    private final LedgerService ledger;
    private final DashboardQueries queries;
    private final Fmt fmt;
    private final GatewayProperties props;

    AdminMerchantPagesController(MerchantService merchants, ApiKeyService apiKeys,
                                 ProviderCredentialService credentials, UserService users, LedgerService ledger,
                                 DashboardQueries queries, Fmt fmt, GatewayProperties props) {
        this.merchants = merchants;
        this.apiKeys = apiKeys;
        this.credentials = credentials;
        this.users = users;
        this.ledger = ledger;
        this.queries = queries;
        this.fmt = fmt;
        this.props = props;
    }

    @GetMapping
    String list(@RequestParam(defaultValue = "0") int page, Model model, HttpServletRequest req) {
        var result = merchants.list(PageRequest.of(Htmx.page(page), AdminPagesController.PAGE_SIZE,
                Sort.by("createdAt").descending()));
        model.addAttribute("results", new PageView<>(result.getContent(), result.getNumber(), result.getSize(),
                result.getTotalElements(), Htmx.requestUri(req)));
        return "admin/merchants";
    }

    @GetMapping("/new")
    String newForm() {
        return "admin/merchant-new";
    }

    /** Renders the result directly (no redirect) because the webhook secret is shown only this once. */
    @PostMapping
    String create(@RequestParam String code, @RequestParam String name, @RequestParam AccountMode accountMode,
                  @RequestParam(required = false) String webhookUrl, @RequestParam(required = false) String maxAmount,
                  Model model) {
        try {
            var created = merchants.create(new MerchantService.CreateCommand(code, name, accountMode, webhookUrl,
                    parseAmount(maxAmount, null)));
            model.addAttribute("merchant", created.merchant());
            model.addAttribute("secret", created.webhookSecret());
            return "admin/merchant-created";
        } catch (ApiException e) {
            model.addAttribute("error", e.getMessage());
            model.addAttribute("form", Map.of("code", code, "name", name, "accountMode", accountMode.name(),
                    "webhookUrl", nullToEmpty(webhookUrl), "maxAmount", nullToEmpty(maxAmount)));
            return "admin/merchant-new";
        }
    }

    @GetMapping("/{id}")
    String detail(@PathVariable UUID id, Model model, HttpServletRequest req) {
        Merchant m = merchants.get(id);
        model.addAttribute("merchant", m);
        model.addAttribute("defaultRateLimit", props.rateLimits() == null ? 600 : props.rateLimits().merchantApiPerMinute());
        model.addAttribute("keys", apiKeys.list(id));
        model.addAttribute("keysBase", "/admin/merchants/" + id + "/api-keys");
        model.addAttribute("credentials", credentials.list(id));
        model.addAttribute("portalUsers", users.listForMerchant(id));
        model.addAttribute("balances", ledger.balances(id));
        model.addAttribute("ledgerEntries", ledger.entries(id, 10, 0));
        model.addAttribute("recent", queries.payments(PaymentFilter.none().forMerchant(id), fmt.zone(), 0, 10,
                Htmx.requestUri(req)));
        return "admin/merchant";
    }

    @PostMapping("/{id}")
    String update(@PathVariable UUID id, @RequestParam String name, @RequestParam AccountMode accountMode,
                  @RequestParam MerchantStatus status, @RequestParam(defaultValue = "") String webhookUrl,
                  @RequestParam(required = false) String maxAmount,
                  @RequestParam(required = false) String rateLimitPerMinute, RedirectAttributes flash) {
        try {
            // Blank fields clear the setting (the service treats "" and 0 as "clear / use the default").
            merchants.update(id, new MerchantService.UpdateCommand(name, accountMode, webhookUrl,
                    parseAmount(maxAmount, 0L), status, parseRateLimit(rateLimitPerMinute)));
            flash.addFlashAttribute("success", "Merchant updated.");
        } catch (ApiException e) {
            if (e.code() == ErrorCode.NOT_FOUND) {
                throw e;
            }
            flash.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/merchants/" + id;
    }

    /** htmx: rotates the signing secret and returns it (shown once). */
    @PostMapping("/{id}/webhook-secret")
    String rotateSecret(@PathVariable UUID id, Model model) {
        model.addAttribute("secret", merchants.rotateWebhookSecret(id).webhookSecret());
        return "fragments/secrets :: webhookSecret";
    }

    // --- API keys (htmx) ---

    @PostMapping("/{id}/api-keys")
    String issueKey(@PathVariable UUID id, @RequestParam ApiEnvironment environment, Model model) {
        var issued = apiKeys.issue(id, environment);
        model.addAttribute("issued", issued);
        model.addAttribute("keys", apiKeys.list(id));
        model.addAttribute("keysBase", "/admin/merchants/" + id + "/api-keys");
        return "fragments/api-keys :: issued";
    }

    @PostMapping("/{id}/api-keys/{keyId}/revoke")
    String revokeKey(@PathVariable UUID id, @PathVariable UUID keyId, Model model) {
        model.addAttribute("key", apiKeys.revoke(id, keyId));
        model.addAttribute("keysBase", "/admin/merchants/" + id + "/api-keys");
        return "fragments/api-keys :: keyRow";
    }

    // --- DIRECT-mode provider credentials ---

    @PostMapping("/{id}/credentials/{provider}")
    String putCredentials(@PathVariable UUID id, @PathVariable ProviderCode provider,
                          @RequestParam Map<String, String> form, RedirectAttributes flash) {
        Map<String, String> values = new HashMap<>(form);
        values.remove("_csrf");
        try {
            credentials.put(id, provider, values);
            flash.addFlashAttribute("success", provider + " credentials saved (encrypted).");
        } catch (ApiException e) {
            if (e.code() == ErrorCode.NOT_FOUND) {
                throw e;
            }
            flash.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/merchants/" + id + "#credentials";
    }

    @PostMapping("/{id}/credentials/{provider}/delete")
    String deleteCredentials(@PathVariable UUID id, @PathVariable ProviderCode provider, RedirectAttributes flash) {
        credentials.delete(id, provider);
        flash.addFlashAttribute("success", provider + " credentials removed.");
        return "redirect:/admin/merchants/" + id + "#credentials";
    }

    // --- portal users ---

    @PostMapping("/{id}/users")
    String createPortalUser(@PathVariable UUID id, @RequestParam String username, @RequestParam String password,
                            RedirectAttributes flash) {
        merchants.get(id);
        try {
            users.create(username, password, UserRole.MERCHANT, id);
            flash.addFlashAttribute("success", "Portal user '" + username.trim() + "' created.");
        } catch (ApiException e) {
            flash.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/merchants/" + id + "#users";
    }

    private static Long parseAmount(String raw, Long blankValue) {
        return parseWhole(raw, blankValue, "Max amount");
    }

    private static Integer parseRateLimit(String raw) {
        Long v = parseWhole(raw, 0L, "Rate limit");
        if (v > Integer.MAX_VALUE) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Rate limit is too large");
        }
        return v.intValue();
    }

    private static Long parseWhole(String raw, Long blankValue, String label) {
        if (raw == null || raw.isBlank()) {
            return blankValue;
        }
        try {
            return Long.parseLong(raw.strip().replace(",", ""));
        } catch (NumberFormatException e) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, label + " must be a whole number");
        }
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
