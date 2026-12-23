package demo.ticket.event;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import demo.ticket.support.AbstractReservationTest;
import demo.ticket.support.TestHttpClient;
import demo.ticket.support.TestHttpClient.Response;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 活動 API，以及 C13（發布後無法修改容量）。 */
class EventApiTest extends AbstractReservationTest {

    @Test
    void adminCreatesEventAndBuyersSeeIt() {
        EventFixture event = createOnSaleEvent(100, 20);
        TestHttpClient buyer = buyer("eva");

        Response detail = buyer.get("/api/events/" + event.eventId());
        assertThat(detail.status()).isEqualTo(200);
        Map<String, Object> json = detail.json();
        assertThat(json).containsEntry("status", "PUBLISHED").containsKey("serverTime");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> types = (List<Map<String, Object>>) json.get("ticketTypes");
        assertThat(types).hasSize(2);
        assertThat(types.get(0)).containsEntry("capacity", 100).containsEntry("availableApprox", 100)
                .containsEntry("soldOut", false).containsEntry("currency", "TWD");

        Response list = buyer.get("/api/events");
        assertThat(list.status()).isEqualTo(200);
        assertThat(list.body()).contains("\"id\":" + event.eventId());
    }

    @Test
    void invalidEventsAreRejected() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        String endBeforeStart = "{\"name\":\"bad\",\"saleStartAt\":\"" + now + "\",\"saleEndAt\":\"" + now.minusSeconds(60)
                + "\",\"ticketTypes\":[{\"name\":\"A\",\"price\":100,\"capacity\":10}]}";
        String duplicateNames = "{\"name\":\"bad\",\"saleStartAt\":\"" + now + "\",\"saleEndAt\":\"" + now.plusSeconds(60)
                + "\",\"ticketTypes\":[{\"name\":\"A\",\"price\":100,\"capacity\":10},"
                + "{\"name\":\"A\",\"price\":100,\"capacity\":10}]}";
        String noTypes = "{\"name\":\"bad\",\"saleStartAt\":\"" + now + "\",\"saleEndAt\":\"" + now.plusSeconds(60)
                + "\",\"ticketTypes\":[]}";

        for (String body : List.of(endBeforeStart, duplicateNames, noTypes)) {
            Response response = admin().postJson("/api/admin/events", body);
            assertThat(response.status()).as(body).isEqualTo(400);
            assertThat(response.json()).containsEntry("code", "VALIDATION_ERROR");
        }
    }

    @Test
    void buyersCannotCreateEvents() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Response response = buyer("evb").postJson("/api/admin/events", "{\"name\":\"x\",\"saleStartAt\":\"" + now
                + "\",\"saleEndAt\":\"" + now.plusSeconds(60) + "\",\"ticketTypes\":[{\"name\":\"A\",\"price\":1,\"capacity\":1}]}");
        assertThat(response.status()).isEqualTo(403);
    }

    @Test
    void unknownEventIsNotFound() {
        assertThat(buyer("evc").get("/api/events/999999999").status()).isEqualTo(404);
    }

    @Test
    void closedEventDisappearsFromTheList() {
        EventFixture event = createOnSaleEvent(5);
        Response closed = admin().postJson("/api/admin/events/" + event.eventId() + "/close", null);

        assertThat(closed.status()).isEqualTo(200);
        assertThat(closed.json()).containsEntry("status", "CLOSED");
        assertThat(admin().get("/api/events").body()).doesNotContain("\"id\":" + event.eventId() + ",");
    }

    @Test
    void c13_capacityCannotBeChangedAfterPublishing() {
        EventFixture event = createOnSaleEvent(10);
        assertThat(reserve(buyer("evd"), newKey(), event.firstType()).status()).isEqualTo(201);
        String path = "/api/admin/events/" + event.eventId();
        String body = "{\"ticketTypes\":[{\"name\":\"T1\",\"price\":1000,\"capacity\":999}]}";

        for (String method : List.of("PUT", "PATCH")) {
            assertThat(admin().sendJson(method, path, body).status()).as(method).isEqualTo(404);
        }
        assertThat(admin().postJson(path + "/capacity", "{\"capacity\":999}").status()).isEqualTo(404);
        assertThat(admin().postJson("/api/admin/ticket-types/" + event.firstType(), "{\"capacity\":999}").status())
                .isEqualTo(404);

        int capacity = jdbc.sql("SELECT capacity FROM inventory WHERE ticket_type_id = :id")
                .param("id", event.firstType()).query(Integer.class).single();
        assertThat(capacity).isEqualTo(10);
        assertThat(available(event.firstType())).isEqualTo(9);
        assertReconciled(event.eventId());
    }
}
