package com.mobilemoney.gateway.user;

import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;
import com.mobilemoney.gateway.merchant.MerchantRepository;

@Service
public class UserService implements UserDetailsService {

    static final int MIN_PASSWORD_LENGTH = 10;

    private final AppUserRepository users;
    private final MerchantRepository merchants;
    private final PasswordEncoder passwordEncoder;
    private final LoginAttemptService loginAttempts;
    private final Clock clock;

    public UserService(AppUserRepository users, MerchantRepository merchants, PasswordEncoder passwordEncoder,
                       LoginAttemptService loginAttempts, Clock clock) {
        this.users = users;
        this.merchants = merchants;
        this.passwordEncoder = passwordEncoder;
        this.loginAttempts = loginAttempts;
        this.clock = clock;
    }

    @Override
    @Transactional(readOnly = true)
    public AppUserDetails loadUserByUsername(String username) {
        return users.findByUsernameIgnoreCase(username)
                .map(u -> AppUserDetails.of(u, loginAttempts.isLocked(u.getUsername())))
                .orElseThrow(() -> new UsernameNotFoundException("Unknown user"));
    }

    /**
     * An enabled user by id, for callers that act on a user's behalf without a password (the web UI API).
     * Disabled or deleted users are empty, so disabling a user also cuts off their UI session.
     */
    @Transactional(readOnly = true)
    public Optional<AppUserDetails> findEnabled(UUID userId) {
        return users.findById(userId)
                .filter(AppUser::isEnabled)
                .map(u -> AppUserDetails.of(u, loginAttempts.isLocked(u.getUsername())));
    }

    @Transactional
    public AppUser create(String username, String password, UserRole role, UUID merchantId) {
        String name = username == null ? "" : username.trim();
        if (name.length() < 3) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Username must be at least 3 characters");
        }
        if (password == null || password.length() < MIN_PASSWORD_LENGTH) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED,
                    "Password must be at least " + MIN_PASSWORD_LENGTH + " characters");
        }
        if (role == UserRole.MERCHANT && (merchantId == null || !merchants.existsById(merchantId))) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Merchant users need a valid merchantId");
        }
        if (role == UserRole.ADMIN && merchantId != null) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Admin users must not have a merchantId");
        }
        if (users.existsByUsernameIgnoreCase(name)) {
            throw new ApiException(ErrorCode.CONFLICT, "Username already exists");
        }
        return users.save(new AppUser(name, passwordEncoder.encode(password), role, merchantId, clock.instant()));
    }

    /** Enabling a user also lifts any failed-login lockout. */
    @Transactional
    public AppUser setEnabled(UUID userId, boolean enabled) {
        AppUser u = users.findById(userId).orElseThrow(() -> ApiException.notFound("User"));
        u.setEnabled(enabled);
        if (enabled) {
            loginAttempts.unlock(u.getUsername());
        }
        return u;
    }

    @Transactional(readOnly = true)
    public List<AppUser> list() {
        return users.findAll();
    }

    @Transactional(readOnly = true)
    public List<AppUser> listForMerchant(UUID merchantId) {
        return users.findByMerchantId(merchantId);
    }

    /** Self-service password change; the current password must be supplied. */
    @Transactional
    public void changePassword(UUID userId, String currentPassword, String newPassword) {
        AppUser u = users.findById(userId).orElseThrow(() -> ApiException.notFound("User"));
        if (currentPassword == null || !passwordEncoder.matches(currentPassword, u.getPasswordHash())) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Current password is incorrect");
        }
        if (newPassword == null || newPassword.length() < MIN_PASSWORD_LENGTH) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED,
                    "Password must be at least " + MIN_PASSWORD_LENGTH + " characters");
        }
        u.setPasswordHash(passwordEncoder.encode(newPassword));
    }

    /** Creates the first ADMIN when none exists. Returns true if one was created. */
    @Transactional
    public boolean bootstrapAdmin(String username, String password) {
        if (users.existsByRole(UserRole.ADMIN)) {
            return false;
        }
        users.save(new AppUser(username, passwordEncoder.encode(password), UserRole.ADMIN, null, clock.instant()));
        return true;
    }
}
