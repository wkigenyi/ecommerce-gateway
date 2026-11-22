package com.mobilemoney.gateway.user;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.DefaultAuthenticationEventPublisher;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;

/**
 * Checks a username and password for the web UI sign-in the same way HTTP Basic does: same user store and password
 * encoder, and the same authentication events, so {@link LoginAttemptService} counts failures and locks the
 * username across every login path.
 */
@Component
public class PasswordAuthenticator {

    private final AuthenticationManager manager;

    PasswordAuthenticator(UserService users, PasswordEncoder passwordEncoder, ApplicationEventPublisher events) {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(users);
        provider.setPasswordEncoder(passwordEncoder);
        ProviderManager providers = new ProviderManager(provider);
        providers.setAuthenticationEventPublisher(new DefaultAuthenticationEventPublisher(events));
        this.manager = providers;
    }

    /**
     * Returns the user, or throws {@code INVALID_CREDENTIALS}. Unknown user, wrong password, disabled and
     * locked accounts all give the same answer, so callers can't tell which usernames exist.
     */
    public AppUserDetails authenticate(String username, String password) {
        try {
            return (AppUserDetails) manager
                    .authenticate(UsernamePasswordAuthenticationToken.unauthenticated(username, password))
                    .getPrincipal();
        } catch (AuthenticationException e) {
            throw new ApiException(ErrorCode.INVALID_CREDENTIALS,
                    "Wrong username or password, or the account is disabled or temporarily locked");
        }
    }
}
