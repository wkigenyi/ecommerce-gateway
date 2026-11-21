package com.mobilemoney.gateway.user;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import com.mobilemoney.gateway.common.config.GatewayProperties;

/** Creates the first admin user from ADMIN_USERNAME / ADMIN_PASSWORD if no admin exists yet. */
@Component
class AdminBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrap.class);

    private final UserService users;
    private final GatewayProperties props;

    AdminBootstrap(UserService users, GatewayProperties props) {
        this.users = users;
        this.props = props;
    }

    @Override
    public void run(ApplicationArguments args) {
        GatewayProperties.BootstrapAdmin admin = props.bootstrapAdmin();
        String username = admin == null || admin.username() == null ? "admin" : admin.username();
        String password = admin == null ? null : admin.password();
        if (password == null || password.isBlank()) {
            log.info("ADMIN_PASSWORD not set; skipping admin bootstrap");
            return;
        }
        if (users.bootstrapAdmin(username, password)) {
            log.warn("Created bootstrap admin user '{}'. Change its password and unset ADMIN_PASSWORD.", username);
        }
    }
}
