package com.mobilemoney.gateway.admin.api;

import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.admin.api.AdminDtos.CreateUserRequest;
import com.mobilemoney.gateway.admin.api.AdminDtos.UpdateUserRequest;
import com.mobilemoney.gateway.admin.api.AdminDtos.UserResponse;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.user.AppUser;
import com.mobilemoney.gateway.user.AppUserDetails;
import com.mobilemoney.gateway.user.UserService;

/** User administration; also served under {@code /api/ui/admin/users} for the web UI. */
@RestController
@RequestMapping({"/api/admin/users", "/api/ui/admin/users"})
class AdminUserController {

    private final UserService users;

    AdminUserController(UserService users) {
        this.users = users;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    UserResponse create(@Valid @RequestBody CreateUserRequest req) {
        return UserResponse.of(users.create(req.username(), req.password(), req.role(), req.merchantId()));
    }

    /** All users (admins first, then by username), or one merchant's portal users with {@code merchantId}. */
    @GetMapping
    List<UserResponse> list(@RequestParam(required = false) UUID merchantId) {
        var found = merchantId == null ? users.list() : users.listForMerchant(merchantId);
        return found.stream()
                .sorted(Comparator.comparing(AppUser::getRole).thenComparing(AppUser::getUsername))
                .map(UserResponse::of)
                .toList();
    }

    /** Enables or disables a user. Nobody can disable their own account (they would lock themselves out). */
    @PatchMapping("/{id}")
    UserResponse update(@PathVariable UUID id, @Valid @RequestBody UpdateUserRequest req,
                        @AuthenticationPrincipal AppUserDetails me) {
        if (!req.enabled() && me != null && id.equals(me.userId())) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "You can't disable your own account");
        }
        return UserResponse.of(users.setEnabled(id, req.enabled()));
    }
}
