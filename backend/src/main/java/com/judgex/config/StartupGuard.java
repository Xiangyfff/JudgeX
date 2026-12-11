package com.judgex.config;

import org.springframework.beans.factory.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Shouts about the settings that are fine on a laptop and dangerous on the internet.
 * Public deployments reject development credentials and unsafe sandbox settings.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class StartupGuard implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(StartupGuard.class);

    /** Must match the default in application.yml. */
    private static final String DEV_SECRET =
            "judgex-dev-secret-please-change-in-production-0123456789";

    private final JudgexProps props;

    public StartupGuard(JudgexProps props) {
        this.props = props;
    }

    @Value("${judgex.public-deployment:false}")
    private boolean publicDeployment;

    @Value("${spring.datasource.password}")
    private String databasePassword;

    @Value("${judgex.seed.enabled}")
    private boolean seedEnabled;

    @Value("${judgex.seed.admin-password}")
    private String adminPassword;

    @Override
    public void run(ApplicationArguments args) {
        if (publicDeployment) {
            if (!"docker".equals(props.sandbox().mode())) {
                throw new IllegalStateException("Public deployment requires JUDGEX_SANDBOX=docker");
            }
            String uidGid = props.sandbox().runAsUser();
            if (uidGid == null || !uidGid.matches("[1-9][0-9]*:[1-9][0-9]*")) {
                throw new IllegalStateException("Public deployment requires a non-root JUDGEX_SANDBOX_USER uid:gid");
            }
            if (weak(props.jwtSecret(), DEV_SECRET, 32)) {
                throw new IllegalStateException("Set a strong JUDGEX_JWT_SECRET for public deployment");
            }
            if (weak(databasePassword, "judgex", 1)) {
                throw new IllegalStateException("Set JUDGEX_DB_PASSWORD for public deployment");
            }
            if (seedEnabled && weak(adminPassword, "admin123", 12)) {
                throw new IllegalStateException("Set a strong JUDGEX_ADMIN_PASSWORD or disable seeding");
            }
        }
        check();
    }

    private static boolean weak(String value, String defaultValue, int minLength) {
        return value == null || value.isBlank() || value.length() < minLength
                || value.equals(defaultValue) || value.startsWith("CHANGE_ME");
    }

    private void check() {
        String mode = props.sandbox() == null ? null : props.sandbox().mode();
        if (mode == null || mode.equalsIgnoreCase("local")) {
            log.warn("sandbox mode is 'local': submitted code runs as this process's user, "
                    + "with no network isolation and no memory limit. Fine for a laptop, "
                    + "not for a public host. Set JUDGEX_SANDBOX=docker before exposing the service.");
        }
        if (DEV_SECRET.equals(props.jwtSecret())) {
            log.warn("judgex.jwt-secret is still the built-in development value, which is public "
                    + "in the repository; anyone could mint an admin token. Set JUDGEX_JWT_SECRET "
                    + "to a random string of 32+ characters.");
        }
    }
}
