package demo.ticket.support;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import demo.ticket.expiry.ExpiryJob;
import demo.ticket.payment.WebhookSigner;
import demo.ticket.support.TestHttpClient.Response;

import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/** 付款與到期測試共用的工具：取得保留、建立付款、模擬金流、直接送簽好的 webhook。 */
public abstract class AbstractPaymentTest extends AbstractReservationTest {

    @Autowired
    protected WebhookSigner signer;

    @Autowired
    protected ExpiryJob expiryJob;

    protected long holdTicket(TestHttpClient buyer, long ticketTypeId) {
        Response response = reserve(buyer, newKey(), ticketTypeId);
        assertThat(response.status()).as(response.body()).isEqualTo(201);
        return response.longField("orderId");
    }

    protected Response createPayment(TestHttpClient client, long orderId) {
        return client.postJson("/api/orders/" + orderId + "/payments", null);
    }

    protected String newPayment(TestHttpClient buyer, long orderId) {
        Response response = createPayment(buyer, orderId);
        assertThat(response.status()).as(response.body()).isEqualTo(201);
        return response.stringField("paymentId");
    }

    protected Response complete(TestHttpClient client, String paymentId, String json) {
        return client.postJson("/sim-provider/payments/" + paymentId + "/complete", json);
    }

    protected static String eventJson(String eventId, String type, String paymentId, int amount) {
        return "{\"eventId\":\"" + eventId + "\",\"type\":\"" + type + "\",\"paymentId\":\"" + paymentId
                + "\",\"amount\":" + amount + ",\"currency\":\"TWD\",\"createdAt\":\"2026-10-21T00:00:00Z\"}";
    }

    protected static String newEventId() {
        return "evt_" + UUID.randomUUID().toString().replace("-", "");
    }

    /** 扮演金流直接送簽好的 webhook（同步，方便驗證每次的處理結果）。 */
    protected Response sendWebhook(String body) {
        return newClient().postRaw("/api/payment-webhooks", body, Map.of(WebhookSigner.HEADER, signer.sign(body)));
    }

    protected String orderStatus(long orderId) {
        return jdbc.sql("SELECT status FROM ticket_order WHERE id = :id").param("id", orderId)
                .query(String.class).single();
    }

    protected String paymentStatus(String paymentId) {
        return jdbc.sql("SELECT status FROM payment WHERE id = :id::uuid").param("id", paymentId)
                .query(String.class).single();
    }

    protected String paymentReason(String paymentId) {
        return jdbc.sql("SELECT status_reason FROM payment WHERE id = :id::uuid").param("id", paymentId)
                .query(String.class).optional().orElse(null);
    }

    protected List<String> eventOutcomes(String paymentId) {
        return jdbc.sql("SELECT outcome FROM payment_event WHERE payment_id = :id::uuid ORDER BY received_at")
                .param("id", paymentId).query(String.class).list();
    }

    /** 讓保留立刻逾期（訂單仍是 HELD，等到期工作處理）。 */
    protected void makeOverdue(long orderId) {
        jdbc.sql("UPDATE ticket_order SET expires_at = clock_timestamp() - interval '1 second' WHERE id = :id")
                .param("id", orderId).update();
    }

    protected void assertReconciliationOk(long eventId) {
        Response report = admin().get("/api/admin/reconciliation?eventId=" + eventId);
        assertThat(report.status()).as(report.body()).isEqualTo(200);
        assertThat(report.json()).as(report.body()).containsEntry("ok", true);
        assertReconciled(eventId);
    }

    protected static void await(String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            sleep(20);
        }
        throw new AssertionError("Timed out waiting for " + what);
    }
}
