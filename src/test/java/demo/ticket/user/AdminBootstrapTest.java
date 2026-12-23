package demo.ticket.user;

import demo.ticket.support.AbstractWebIntegrationTest;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;

class AdminBootstrapTest extends AbstractWebIntegrationTest {

    @Autowired
    AdminBootstrap bootstrap;

    @Autowired
    PasswordEncoder passwordEncoder;

    @Test
    void createsAdminFromInitialPassword() {
        String hash = jdbc.sql("SELECT password_hash FROM app_user WHERE username = 'admin' AND role = 'ADMIN'")
                .query(String.class)
                .single();

        assertThat(hash).startsWith("$2");
        assertThat(passwordEncoder.matches(ADMIN_PASSWORD, hash)).isTrue();
    }

    @Test
    void runningAgainDoesNotCreateASecondAdmin() {
        bootstrap.run(new DefaultApplicationArguments());
        bootstrap.run(new DefaultApplicationArguments());

        long admins = jdbc.sql("SELECT count(*) FROM app_user WHERE role = 'ADMIN'").query(Long.class).single();
        assertThat(admins).isEqualTo(1);
    }
}
