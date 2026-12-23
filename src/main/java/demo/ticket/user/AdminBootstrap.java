package demo.ticket.user;

import demo.ticket.config.DemoProperties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/** 規格書第 4 節：資料庫沒有 ADMIN 時，以 ADMIN_INITIAL_PASSWORD 建立 admin 帳號。 */
@Component
public class AdminBootstrap implements ApplicationRunner {

    static final String ADMIN_USERNAME = "admin";
    private static final int MIN_PASSWORD_LENGTH = 8;
    private static final Logger log = LoggerFactory.getLogger(AdminBootstrap.class);

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final DemoProperties properties;

    public AdminBootstrap(UserRepository users, PasswordEncoder passwordEncoder, DemoProperties properties) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.properties = properties;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (users.adminExists()) {
            log.info("Admin account already exists; skipping bootstrap");
            return;
        }
        String password = properties.admin().initialPassword();
        if (!StringUtils.hasText(password)) {
            log.warn("No ADMIN account found and ADMIN_INITIAL_PASSWORD is empty; skipping bootstrap");
            return;
        }
        if (password.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalStateException(
                    "ADMIN_INITIAL_PASSWORD must be at least " + MIN_PASSWORD_LENGTH + " characters");
        }
        int created = users.insertIfAbsent(ADMIN_USERNAME, passwordEncoder.encode(password), Role.ADMIN);
        if (created == 1) {
            log.info("Created initial admin account '{}'", ADMIN_USERNAME);
        } else if (!users.adminExists()) {
            log.warn("Username '{}' is taken by a non-admin account; no admin was created", ADMIN_USERNAME);
        }
    }
}
