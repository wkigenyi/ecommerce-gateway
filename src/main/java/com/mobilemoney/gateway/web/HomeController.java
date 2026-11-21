package com.mobilemoney.gateway.web;

import org.springframework.stereotype.Controller;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.user.AppUserDetails;
import com.mobilemoney.gateway.user.UserRole;
import com.mobilemoney.gateway.user.UserService;

/** Login, the role-based landing redirect, and the password change page shared by admins and merchants. */
@Controller
class HomeController {

    private final UserService users;

    HomeController(UserService users) {
        this.users = users;
    }

    @GetMapping("/")
    String home(@AuthenticationPrincipal AppUserDetails user) {
        return user.role() == UserRole.ADMIN ? "redirect:/admin" : "redirect:/portal";
    }

    @GetMapping("/login")
    String login() {
        return "login";
    }

    @GetMapping("/account/password")
    String passwordForm() {
        return "account/password";
    }

    @PostMapping("/account/password")
    String changePassword(@AuthenticationPrincipal AppUserDetails user, @RequestParam String currentPassword,
                          @RequestParam String newPassword, @RequestParam String confirmPassword,
                          RedirectAttributes flash) {
        if (!newPassword.equals(confirmPassword)) {
            flash.addFlashAttribute("error", "The new passwords do not match.");
            return "redirect:/account/password";
        }
        try {
            users.changePassword(user.userId(), currentPassword, newPassword);
        } catch (ApiException e) {
            flash.addFlashAttribute("error", e.getMessage());
            return "redirect:/account/password";
        }
        flash.addFlashAttribute("success", "Password changed.");
        // Redirect straight to the landing page: a flash attribute would be consumed by an intermediate "/".
        return user.role() == UserRole.ADMIN ? "redirect:/admin" : "redirect:/portal";
    }
}
