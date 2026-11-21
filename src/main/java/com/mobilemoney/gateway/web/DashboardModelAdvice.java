package com.mobilemoney.gateway.web;

import java.util.List;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;

import com.mobilemoney.gateway.merchant.AccountMode;
import com.mobilemoney.gateway.merchant.ApiEnvironment;
import com.mobilemoney.gateway.merchant.MerchantRepository;
import com.mobilemoney.gateway.merchant.MerchantStatus;
import com.mobilemoney.gateway.payment.PaymentStatus;
import com.mobilemoney.gateway.provider.ProviderCode;
import com.mobilemoney.gateway.webhook.WebhookDelivery;
import com.mobilemoney.gateway.user.AppUserDetails;
import com.mobilemoney.gateway.user.UserRole;

/** Adds what the page layout needs: the logged-in user, their merchant (portal users), and the current path. */
@ControllerAdvice(basePackageClasses = DashboardModelAdvice.class)
class DashboardModelAdvice {

    private final MerchantRepository merchants;

    DashboardModelAdvice(MerchantRepository merchants) {
        this.merchants = merchants;
    }

    @ModelAttribute
    void addLayoutAttributes(Model model, HttpServletRequest request) {
        model.addAttribute("currentPath", request.getRequestURI());
        // Option lists for filters and forms (Thymeleaf 3.1 restricts T(...) class access in templates).
        model.addAttribute("paymentStatuses", PaymentStatus.values());
        model.addAttribute("networks", List.of(ProviderCode.MTN, ProviderCode.AIRTEL));
        model.addAttribute("environments", ApiEnvironment.values());
        model.addAttribute("accountModes", AccountMode.values());
        model.addAttribute("merchantStatuses", MerchantStatus.values());
        model.addAttribute("webhookStatuses", WebhookDelivery.Status.values());
        AppUserDetails user = currentUser();
        if (user == null) {
            return;
        }
        model.addAttribute("currentUser", user);
        model.addAttribute("isAdmin", user.role() == UserRole.ADMIN);
        if (user.role() == UserRole.MERCHANT && user.merchantId() != null) {
            merchants.findById(user.merchantId()).ifPresent(m -> model.addAttribute("currentMerchant", m));
        }
    }

    static AppUserDetails currentUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof AppUserDetails u ? u : null;
    }
}
