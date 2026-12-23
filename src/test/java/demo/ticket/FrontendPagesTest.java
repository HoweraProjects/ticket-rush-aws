package demo.ticket;

import java.util.Map;

import demo.ticket.support.AbstractReservationTest;
import demo.ticket.support.TestHttpClient;
import demo.ticket.support.TestHttpClient.Response;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 規格書第 8 節的頁面：靜態檔不必登入就能取得（資料仍要經過需要登入的 API），並載入各自的腳本。 */
class FrontendPagesTest extends AbstractReservationTest {

    private static final Map<String, String> PAGES = Map.of(
            "/login.html", "/js/login.js",
            "/events.html", "/js/events.js",
            "/event.html", "/js/event.js",
            "/order.html", "/js/order.js",
            "/sim-pay.html", "/js/sim-pay.js",
            "/my-orders.html", "/js/my-orders.js",
            "/admin.html", "/js/admin.js",
            "/demo.html", "/js/demo.js");

    @Test
    void pagesAndScriptsAreServedWithoutLogin() {
        TestHttpClient anonymous = newClient();
        PAGES.forEach((page, script) -> {
            Response html = anonymous.get(page, Map.of("Accept", "text/html"));
            assertThat(html.status()).as(page).isEqualTo(200);
            assertThat(html.body()).as(page).contains("/js/api.js").contains(script);
            assertThat(anonymous.get(script, Map.of("Accept", "*/*")).status()).as(script).isEqualTo(200);
        });
        assertThat(anonymous.get("/css/app.css", Map.of("Accept", "text/css")).status()).isEqualTo(200);
        assertThat(anonymous.get("/js/common.js", Map.of("Accept", "*/*")).status()).isEqualTo(200);
    }

    @Test
    void dataStillRequiresLogin() {
        assertThat(newClient().get("/api/events").status()).isEqualTo(401);
    }

    @Test
    void adminEventListIncludesClosedEventsAndIsAdminOnly() {
        EventFixture open = createOnSaleEvent(5);
        EventFixture closed = createOnSaleEvent(5);
        admin().postJson("/api/admin/events/" + closed.eventId() + "/close", null);

        Response list = admin().get("/api/admin/events");
        assertThat(list.status()).isEqualTo(200);
        assertThat(list.body()).contains("\"id\":" + open.eventId() + ",").contains("\"id\":" + closed.eventId() + ",")
                .contains("\"CLOSED\"");

        assertThat(buyer("fpa").get("/api/admin/events").status()).isEqualTo(403);
    }
}
