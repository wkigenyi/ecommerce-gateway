package com.mobilemoney.gateway.ui.api;

import java.util.UUID;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import com.mobilemoney.gateway.merchant.Merchant;
import com.mobilemoney.gateway.merchant.MerchantStatus;
import com.mobilemoney.gateway.user.AppUserDetails;
import com.mobilemoney.gateway.user.UserRole;

public final class UiDtos {

    private UiDtos() {}

    public record LoginRequest(@NotBlank @Size(max = 128) String username,
                               @NotBlank @Size(max = 256) String password) {}

    /** The signed-in user as the UI needs it. {@code merchant} is null for admins. */
    public record SessionUserResponse(UUID userId, String username, UserRole role, MerchantSummary merchant) {
        static SessionUserResponse of(AppUserDetails user, Merchant merchant) {
            return new SessionUserResponse(user.userId(), user.username(), user.role(),
                    merchant == null ? null : MerchantSummary.of(merchant));
        }
    }

    public record MerchantSummary(UUID id, String code, String name, MerchantStatus status) {
        static MerchantSummary of(Merchant m) {
            return new MerchantSummary(m.getId(), m.getCode(), m.getName(), m.getStatus());
        }
    }
}
