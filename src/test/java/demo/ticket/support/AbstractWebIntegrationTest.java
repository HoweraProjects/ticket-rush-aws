package demo.ticket.support;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** 啟動完整應用（真正的 HTTP 埠）並連到共用的 PostgreSQL 容器。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
public abstract class AbstractWebIntegrationTest {

    protected static final String ADMIN_PASSWORD = "admin-pass-123";

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        TestDatabase.register(registry);
    }

    @Value("${local.server.port}")
    protected int port;

    @Autowired
    protected JdbcClient jdbc;

    protected TestHttpClient newClient() {
        return new TestHttpClient("http://localhost:" + port);
    }

    protected TestHttpClient loggedIn(String username, String password) {
        TestHttpClient client = newClient();
        TestHttpClient.Response response = client.postJson("/api/login", loginJson(username, password));
        if (response.status() != 200) {
            throw new IllegalStateException("Login failed for " + username + ": " + response.status() + " " + response.body());
        }
        return client;
    }

    protected static String loginJson(String username, String password) {
        return "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}";
    }
}
