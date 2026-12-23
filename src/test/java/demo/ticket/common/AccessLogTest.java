package demo.ticket.common;

import java.util.Map;

import demo.ticket.support.AbstractReservationTest;
import demo.ticket.support.TestHttpClient;
import demo.ticket.support.TestHttpClient.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static org.assertj.core.api.Assertions.assertThat;

/** 規格書第 10 節：每個請求一行存取日誌，帶節點、請求 ID、使用者、路徑、狀態碼、耗時、結果代碼，不帶密碼。 */
@ExtendWith(OutputCaptureExtension.class)
class AccessLogTest extends AbstractReservationTest {

    @Test
    void reservationsAreLoggedWithUserAndResult(CapturedOutput output) {
        EventFixture event = createOnSaleEvent(1);
        TestHttpClient buyer = buyer("alg");
        long userId = buyer.get("/api/me").longField("userId");
        String key = newKey();

        Response held = reserve(buyer, key, event.firstType());
        assertThat(held.status()).isEqualTo(201);
        assertThat(accessLine(output, held)).contains("POST /api/reservations 201 HELD ", " user=" + userId,
                "test-node");

        Response replay = reserve(buyer, key, event.firstType());
        assertThat(accessLine(output, replay)).contains("POST /api/reservations 200 REPLAY ", " user=" + userId);

        Response soldOut = reserve(buyer, newKey(), event.firstType());
        assertThat(soldOut.status()).isEqualTo(409);
        assertThat(accessLine(output, soldOut)).contains("POST /api/reservations 409 SOLD_OUT ", " user=" + userId);
    }

    @Test
    void rejectedRequestsCarryReasonAndKnownUser(CapturedOutput output) {
        Response anonymous = newClient().get("/api/me");
        assertThat(accessLine(output, anonymous)).contains("GET /api/me 401 UNAUTHENTICATED ", " user=-");

        TestHttpClient buyer = buyer("alh");
        long userId = buyer.get("/api/me").longField("userId");
        Response forbidden = buyer.get("/api/admin/events");
        assertThat(forbidden.status()).isEqualTo(403);
        assertThat(accessLine(output, forbidden)).contains("GET /api/admin/events 403 FORBIDDEN ", " user=" + userId);
    }

    @Test
    void loginIsLoggedWithoutPassword(CapturedOutput output) {
        buyer("ali");
        TestHttpClient client = newClient();
        Response login = client.postJson("/api/login", loginJson("ali0001", BUYER_PASSWORD));
        assertThat(login.status()).isEqualTo(200);

        String line = accessLine(output, login);
        assertThat(line).contains("POST /api/login 200 - ", " user=" + login.longField("userId"));
        assertThat(output.getAll()).doesNotContain(BUYER_PASSWORD);
    }

    @Test
    void queryStringIsNotLogged(CapturedOutput output) {
        Response response = admin().get("/api/admin/payments?status=REFUND_REQUIRED", Map.of());
        assertThat(accessLine(output, response)).contains("GET /api/admin/payments 200 ").doesNotContain("REFUND_REQUIRED");
    }

    /** 存取日誌在回應送出後才寫，稍等一下再找這個請求 ID 的那一行。 */
    private static String accessLine(CapturedOutput output, Response response) {
        String requestId = response.header("X-Request-Id");
        assertThat(requestId).isNotBlank();
        for (int attempt = 0; attempt < 50; attempt++) {
            for (String line : output.getAll().split("\\R")) {
                if (line.contains(requestId) && line.contains(" user=")) {
                    return line;
                }
            }
            sleep(20);
        }
        throw new AssertionError("找不到請求 " + requestId + " 的存取日誌");
    }
}
