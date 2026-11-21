package com.mobilemoney.gateway.web;

import java.util.Comparator;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.user.AppUser;
import com.mobilemoney.gateway.user.AppUserDetails;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;

/** Dashboard logins: admins are created here, merchant portal users from the merchant page. */
@Controller
@RequestMapping("/admin/users")
class AdminUserPagesController {

    private final UserService users;
    private final DashboardQueries queries;

    AdminUserPagesController(UserService users, DashboardQueries queries) {
        this.users = users;
        this.queries = queries;
    }

    @GetMapping
    String list(Model model) {
        model.addAttribute("users", users.list().stream()
                .sorted(Comparator.comparing(AppUser::getRole).thenComparing(AppUser::getUsername))
                .toList());
        Map<UUID, String> codes = queries.merchantOptions().stream()
                .collect(Collectors.toMap(DashboardQueries.MerchantOption::id, DashboardQueries.MerchantOption::code));
        model.addAttribute("merchantCodes", codes);
        return "admin/users";
    }

    @PostMapping
    String createAdmin(@RequestParam String username, @RequestParam String password, RedirectAttributes flash) {
        try {
            users.create(username, password, UserRole.ADMIN, null);
            flash.addFlashAttribute("success", "Admin '" + username.trim() + "' created.");
        } catch (ApiException e) {
            flash.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/users";
    }

    @PostMapping("/{id}/enabled")
    String setEnabled(@PathVariable UUID id, @RequestParam boolean enabled,
                      @RequestParam(defaultValue = "/admin/users") String returnTo,
                      @AuthenticationPrincipal AppUserDetails me, RedirectAttributes flash) {
        if (id.equals(me.userId()) && !enabled) {
            flash.addFlashAttribute("error", "You can't disable your own account.");
        } else {
            AppUser u = users.setEnabled(id, enabled);
            flash.addFlashAttribute("success", "'" + u.getUsername() + "' " + (enabled ? "enabled." : "disabled."));
        }
        return "redirect:" + safeReturn(returnTo);
    }

    /** Only same-app admin paths, so the parameter can't be used as an open redirect. */
    private static String safeReturn(String returnTo) {
        return returnTo.startsWith("/admin/") && !returnTo.startsWith("//") && !returnTo.contains("\\")
                ? returnTo : "/admin/users";
    }
}
