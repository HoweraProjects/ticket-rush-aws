package demo.ticket.user;

import java.util.Map;

import demo.ticket.support.AbstractWebIntegrationTest;
import demo.ticket.support.TestHttpClient;
import demo.ticket.support.TestHttpClient.Response;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 登入、權限、CSRF、批次建帳號、登出與登入鎖定，全部走真正的 HTTP。 */
class AuthFlowTest extends AbstractWebIntegrationTest {

    @Test
    void healthIsPublicAndCarriesTracingHeaders() {
        Response response = newClient().get("/health");

        assertThat(response.status()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("ok");
        assertThat(response.header("X-Node-Id")).isEqualTo("test-node");
        assertThat(response.header("X-App-Version")).isNotBlank();
        assertThat(response.header("X-Request-Id")).isNotBlank();
    }

    @Test
    void requestIdFromAlbIsReused() {
        Response response = newClient().get("/health", Map.of("X-Amzn-Trace-Id", "Root=1-abc-def"));

        assertThat(response.header("X-Request-Id")).isEqualTo("Root=1-abc-def");
    }

    @Test
    void apiRequiresLogin() {
        Response response = newClient().get("/api/me");

        assertThat(response.status()).isEqualTo(401);
        assertThat(response.json()).containsEntry("code", "UNAUTHENTICATED").containsEntry("nodeId", "test-node");
    }

    @Test
    void loginWithoutCsrfTokenIsRejected() {
        Response response = newClient().postJsonWithoutCsrf("/api/login", loginJson("admin", ADMIN_PASSWORD));

        assertThat(response.status()).isEqualTo(403);
        assertThat(response.json()).containsEntry("code", "CSRF_INVALID");
    }

    @Test
    void wrongPasswordIsRejected() {
        Response response = newClient().postJson("/api/login", loginJson("admin", "wrong-password"));

        assertThat(response.status()).isEqualTo(401);
        assertThat(response.json()).containsEntry("code", "INVALID_CREDENTIALS");
    }

    @Test
    void invalidBodyIsAValidationError() {
        Response response = newClient().postJson("/api/login", "{\"username\":\"\"}");

        assertThat(response.status()).isEqualTo(400);
        assertThat(response.json()).containsEntry("code", "VALIDATION_ERROR");
    }

    @Test
    void adminLogsInAndSessionIsStoredInDatabase() {
        TestHttpClient client = newClient();
        Response login = client.postJson("/api/login", loginJson("admin", ADMIN_PASSWORD));

        assertThat(login.status()).isEqualTo(200);
        assertThat(login.json()).containsEntry("username", "admin").containsEntry("role", "ADMIN");
        assertThat(client.cookie("SESSION")).isPresent();

        long sessions = jdbc.sql("SELECT count(*) FROM spring_session WHERE principal_name = 'admin'")
                .query(Long.class).single();
        assertThat(sessions).isPositive();

        Response me = client.get("/api/me");
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.json()).containsEntry("username", "admin");
    }

    @Test
    void adminCreatesBuyersInBulkAndBuyerCannotUseAdminApi() {
        TestHttpClient admin = loggedIn("admin", ADMIN_PASSWORD);
        String body = "{\"prefix\":\"flow\",\"count\":50,\"password\":\"buyer-pass-1\"}";

        Response first = admin.postJson("/api/admin/users/bulk", body);
        assertThat(first.status()).isEqualTo(200);
        assertThat(first.json())
                .containsEntry("created", 50)
                .containsEntry("firstUsername", "flow0001")
                .containsEntry("lastUsername", "flow0050");

        Response second = admin.postJson("/api/admin/users/bulk", body);
        assertThat(second.json()).containsEntry("created", 0).containsEntry("skipped", 50);

        TestHttpClient buyer = loggedIn("flow0007", "buyer-pass-1");
        assertThat(buyer.get("/api/me").json()).containsEntry("role", "BUYER");

        Response forbidden = buyer.postJson("/api/admin/users/bulk",
                "{\"prefix\":\"evil\",\"count\":1,\"password\":\"whatever-1\"}");
        assertThat(forbidden.status()).isEqualTo(403);
        assertThat(forbidden.json()).containsEntry("code", "FORBIDDEN");
    }

    @Test
    void logoutEndsTheSession() {
        TestHttpClient client = loggedIn("admin", ADMIN_PASSWORD);

        Response logout = client.postJson("/api/logout", null);
        assertThat(logout.status()).isEqualTo(204);
        assertThat(client.get("/api/me").status()).isEqualTo(401);
    }

    @Test
    void repeatedFailuresLockTheAccountOnThisNode() {
        TestHttpClient admin = loggedIn("admin", ADMIN_PASSWORD);
        admin.postJson("/api/admin/users/bulk", "{\"prefix\":\"lock\",\"count\":1,\"password\":\"right-pass-1\"}");

        TestHttpClient client = newClient();
        for (int i = 0; i < 5; i++) {
            assertThat(client.postJson("/api/login", loginJson("lock0001", "wrong-pass")).status()).isEqualTo(401);
        }

        Response locked = client.postJson("/api/login", loginJson("lock0001", "right-pass-1"));
        assertThat(locked.status()).isEqualTo(429);
        assertThat(locked.json()).containsEntry("code", "LOGIN_LOCKED");
        assertThat(locked.header("Retry-After")).isNotBlank();
    }
}
