package com.mobilemoney.gateway.ui.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.user.AppUserDetails;
import com.mobilemoney.gateway.user.UserService;

/** The signed-in user's own account (any role), as the dashboard's "Change password" page. */
@RestController
@RequestMapping("/api/ui/account")
class UiAccountController {

    private final UserService users;

    UiAccountController(UserService users) {
        this.users = users;
    }

    /**
     * 204 on success. A wrong current password or a too-short new one is 400 VALIDATION_FAILED with the
     * reason, as on the dashboard. Matching "new" and "confirm" is the form's job.
     */
    @PostMapping("/password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void changePassword(@AuthenticationPrincipal AppUserDetails user, @Valid @RequestBody ChangePasswordRequest req) {
        users.changePassword(user.userId(), req.currentPassword(), req.newPassword());
    }

    record ChangePasswordRequest(@NotNull @Size(max = 256) String currentPassword,
                                 @NotNull @Size(max = 256) String newPassword) {}
}
