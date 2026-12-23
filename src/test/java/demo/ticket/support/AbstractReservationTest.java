package demo.ticket.support;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import demo.ticket.common.FaultInjector;
import demo.ticket.reservation.ReservationStats;
import demo.ticket.support.TestHttpClient.Response;
import org.junit.jupiter.api.AfterEach;

import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/** 搶票測試共用的工具：建立活動、準備已登入的購票者、送出搶票、對帳。 */
public abstract class AbstractReservationTest extends AbstractWebIntegrationTest {

    protected static final String BUYER_PASSWORD = "buyer-pass-1";

    /** 已登入的 client 依「埠號:帳號」快取，同一個 Spring context 內的測試共用。 */
    private static final Map<String, TestHttpClient> CLIENTS = new ConcurrentHashMap<>();

    @Autowired
    protected FaultInjector faults;

    @Autowired
    protected ReservationStats stats;

    @AfterEach
    void clearFaults() {
        faults.clear();
    }

    protected record EventFixture(long eventId, List<Long> ticketTypeIds) {
        public long firstType() {
            return ticketTypeIds.get(0);
        }
    }

    protected TestHttpClient admin() {
        return CLIENTS.computeIfAbsent(port + ":admin", k -> loggedIn("admin", ADMIN_PASSWORD));
    }

    /** 建立「已開賣、明天結束」的活動，每個容量一個票種。 */
    protected EventFixture createOnSaleEvent(int... capacities) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        return createEvent(now.minus(1, ChronoUnit.MINUTES), now.plus(1, ChronoUnit.DAYS), capacities);
    }

    protected EventFixture createEvent(Instant saleStartAt, Instant saleEndAt, int... capacities) {
        StringBuilder types = new StringBuilder();
        for (int i = 0; i < capacities.length; i++) {
            if (i > 0) {
                types.append(',');
            }
            types.append("{\"name\":\"T").append(i + 1).append("\",\"price\":1000,\"capacity\":")
                    .append(capacities[i]).append('}');
        }
        String body = "{\"name\":\"test-" + UUID.randomUUID() + "\",\"venue\":\"Hall\","
                + "\"saleStartAt\":\"" + saleStartAt + "\",\"saleEndAt\":\"" + saleEndAt + "\","
                + "\"ticketTypes\":[" + types + "]}";
        Response response = admin().postJson("/api/admin/events", body);
        assertThat(response.status()).as(response.body()).isEqualTo(201);
        long eventId = response.longField("id");
        List<Long> ids = jdbc.sql("SELECT id FROM ticket_type WHERE event_id = :id ORDER BY id")
                .param("id", eventId).query(Long.class).list();
        return new EventFixture(eventId, ids);
    }

    /** 批次建立 prefix0001～prefixNNNN 並各自登入；同一個 prefix 只建一次。 */
    protected List<TestHttpClient> buyers(String prefix, int count) {
        Response created = admin().postJson("/api/admin/users/bulk",
                "{\"prefix\":\"" + prefix + "\",\"count\":" + count + ",\"password\":\"" + BUYER_PASSWORD + "\"}");
        assertThat(created.status()).as(created.body()).isEqualTo(200);
        List<TestHttpClient> clients = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            String username = prefix + String.format("%04d", i);
            clients.add(CLIENTS.computeIfAbsent(port + ":" + username, k -> loggedIn(username, BUYER_PASSWORD)));
        }
        return clients;
    }

    protected TestHttpClient buyer(String prefix) {
        return buyers(prefix, 1).get(0);
    }

    protected static String newKey() {
        return UUID.randomUUID().toString();
    }

    protected Response reserve(TestHttpClient client, String key, long ticketTypeId) {
        return client.postJson("/api/reservations", "{\"ticketTypeId\":" + ticketTypeId + "}",
                Map.of("Idempotency-Key", key));
    }

    /** 像前端一樣：遇到 429／503 就用原 key 重試，直到拿到明確結果。 */
    protected Response reserveUntilDefinitive(TestHttpClient client, String key, long ticketTypeId) {
        for (int attempt = 0; attempt < 1_000; attempt++) {
            Response response = reserve(client, key, ticketTypeId);
            if (response.status() != 429 && response.status() != 503) {
                return response;
            }
            sleep(5 + (long) (Math.random() * 20));
        }
        throw new IllegalStateException("Never got a definitive reservation result");
    }

    protected int available(long ticketTypeId) {
        return jdbc.sql("SELECT available FROM inventory WHERE ticket_type_id = :id")
                .param("id", ticketTypeId).query(Integer.class).single();
    }

    protected long ordersFor(long ticketTypeId) {
        return jdbc.sql("SELECT count(*) FROM ticket_order WHERE ticket_type_id = :id")
                .param("id", ticketTypeId).query(Long.class).single();
    }

    /** 模擬到期工作：把訂單改成 EXPIRED 並回補一張（模組 3 才有真正的到期工作）。 */
    protected void expireOrder(long orderId) {
        long ticketTypeId = jdbc.sql("""
                        UPDATE ticket_order SET status = 'EXPIRED', expired_at = clock_timestamp()
                        WHERE id = :id AND status = 'HELD'
                        RETURNING ticket_type_id
                        """)
                .param("id", orderId).query(Long.class).single();
        jdbc.sql("UPDATE inventory SET available = available + 1 WHERE ticket_type_id = :id")
                .param("id", ticketTypeId).update();
    }

    /** 規格書第 5.5 節第 1 項：每個票種 capacity − available − held − confirmed = 0。 */
    protected void assertReconciled(long eventId) {
        List<Map<String, Object>> rows = jdbc.sql("""
                        SELECT i.ticket_type_id,
                               i.capacity - i.available
                                 - count(o.id) FILTER (WHERE o.status = 'HELD')
                                 - count(o.id) FILTER (WHERE o.status = 'CONFIRMED') AS diff
                        FROM inventory i
                        JOIN ticket_type t ON t.id = i.ticket_type_id
                        LEFT JOIN ticket_order o ON o.ticket_type_id = i.ticket_type_id
                        WHERE t.event_id = :eventId
                        GROUP BY i.ticket_type_id, i.capacity, i.available
                        """)
                .param("eventId", eventId)
                .query()
                .listOfRows();
        assertThat(rows).isNotEmpty();
        assertThat(rows).allSatisfy(row -> assertThat(((Number) row.get("diff")).longValue())
                .as("reconciliation diff for ticket type " + row.get("ticket_type_id"))
                .isZero());
    }

    protected static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
