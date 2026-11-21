package com.mobilemoney.gateway.user;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

/**
 * Logged-in dashboard / admin API user. Merchant users carry their merchant id for data scoping.
 * {@code accountNonLocked} is false while the username is locked out after failed logins.
 */
public record AppUserDetails(UUID userId, String username, String passwordHash, UserRole role, UUID merchantId,
                             boolean enabled, boolean accountNonLocked) implements UserDetails {

    static AppUserDetails of(AppUser u, boolean locked) {
        return new AppUserDetails(u.getId(), u.getUsername(), u.getPasswordHash(), u.getRole(), u.getMerchantId(),
                u.isEnabled(), !locked);
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return List.of(new SimpleGrantedAuthority("ROLE_" + role.name()));
    }

    @Override public String getPassword() { return passwordHash; }
    @Override public String getUsername() { return username; }
    @Override public boolean isEnabled() { return enabled; }
    @Override public boolean isAccountNonLocked() { return accountNonLocked; }

    @Override
    public String toString() {
        return "AppUserDetails[" + username + ", " + role + "]";
    }
}
