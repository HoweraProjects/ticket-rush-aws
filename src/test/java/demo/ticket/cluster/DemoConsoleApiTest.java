package demo.ticket.cluster;

import java.util.Map;

import demo.ticket.support.AbstractReservationTest;
import demo.ticket.support.TestHttpClient;
import demo.ticket.support.TestHttpClient.Response;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 展示控制台用到的管理 API：本機的叢集資訊、節點的延遲統計。 */
class DemoConsoleApiTest extends AbstractReservationTest {

    @Test
    void clusterInfoIsUnavailableLocallyAndAdminOnly() {
        Response asAdmin = admin().get("/api/admin/cluster");
        assertThat(asAdmin.status()).isEqualTo(200);
        assertThat(asAdmin.json()).containsEntry("available", false);
        assertThat(asAdmin.stringField("reason")).contains("本機");

        assertThat(buyer("dca").get("/api/admin/cluster").status()).isEqualTo(403);
        assertThat(newClient().get("/api/admin/cluster").status()).isEqualTo(401);
    }

    @Test
    @SuppressWarnings("unchecked")
    void runtimeReportsServerSideLatencyOfReservationsAndReads() {
        EventFixture event = createOnSaleEvent(5);
        TestHttpClient buyer = buyer("dcb");
        assertThat(reserve(buyer, newKey(), event.firstType()).status()).isEqualTo(201);
        assertThat(buyer.get("/api/events/" + event.eventId()).status()).isEqualTo(200);

        Response runtime = admin().get("/api/admin/runtime");

        Map<String, Object> latency = (Map<String, Object>) runtime.json().get("latency");
        Map<String, Object> reservation = (Map<String, Object>) latency.get("reservation");
        Map<String, Object> read = (Map<String, Object>) latency.get("read");
        assertThat(((Number) reservation.get("count")).intValue()).isGreaterThanOrEqualTo(1);
        assertThat(((Number) reservation.get("p95")).doubleValue()).isPositive();
        assertThat(((Number) read.get("count")).intValue()).isGreaterThanOrEqualTo(1);
        assertThat(((Number) reservation.get("windowSeconds")).intValue()).isEqualTo(10);
    }
}
