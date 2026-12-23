package demo.ticket.payment;

import java.util.List;
import java.util.Map;

import demo.ticket.support.AbstractPaymentTest;
import demo.ticket.support.TestHttpClient;
import demo.ticket.support.TestHttpClient.Response;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 付款流程：建立付款、模擬金流成功／失敗、逾期、訂單查詢、需退款處理。 */
class PaymentFlowTest extends AbstractPaymentTest {

    @Test
    void creatingAPaymentReusesThePendingOne() {
        EventFixture event = createOnSaleEvent(5);
        TestHttpClient buyer = buyer("pfa");
        long orderId = holdTicket(buyer, event.firstType());

        Response first = createPayment(buyer, orderId);
        assertThat(first.status()).isEqualTo(201);
        assertThat(first.json()).containsEntry("status", "PENDING").containsEntry("amount", 1000)
                .containsEntry("currency", "TWD");
        assertThat(first.stringField("payUrl")).isEqualTo("/sim-pay.html?paymentId=" + first.stringField("paymentId"));

        Response second = createPayment(buyer, orderId);
        assertThat(second.status()).isEqualTo(200);
        assertThat(second.stringField("paymentId")).isEqualTo(first.stringField("paymentId"));
    }

    @Test
    void successfulPaymentConfirmsTheOrder() {
        EventFixture event = createOnSaleEvent(5);
        TestHttpClient buyer = buyer("pfb");
        long orderId = holdTicket(buyer, event.firstType());
        String paymentId = newPayment(buyer, orderId);

        Response accepted = complete(buyer, paymentId, "{\"outcome\":\"SUCCEEDED\"}");
        assertThat(accepted.status()).isEqualTo(202);
        await("order confirmed", () -> "CONFIRMED".equals(orderStatus(orderId)));

        assertThat(paymentStatus(paymentId)).isEqualTo("SUCCEEDED");
        assertThat(eventOutcomes(paymentId)).containsExactly("APPLIED");
        assertThat(available(event.firstType())).isEqualTo(4);

        Response detail = buyer.get("/api/orders/" + orderId);
        assertThat(detail.json()).containsEntry("status", "CONFIRMED").containsKey("confirmedAt");
        assertThat(detail.body()).contains(paymentId).contains("\"SUCCEEDED\"");

        assertThat(createPayment(buyer, orderId).json()).containsEntry("code", "ORDER_NOT_PAYABLE");
        assertThat(complete(buyer, paymentId, "{\"outcome\":\"SUCCEEDED\"}").json())
                .containsEntry("code", "PAYMENT_NOT_PENDING");
        assertReconciliationOk(event.eventId());
    }

    @Test
    void failedPaymentKeepsTheHoldAndAllowsAnotherAttempt() {
        EventFixture event = createOnSaleEvent(5);
        TestHttpClient buyer = buyer("pfc");
        long orderId = holdTicket(buyer, event.firstType());
        String failed = newPayment(buyer, orderId);

        complete(buyer, failed, "{\"outcome\":\"FAILED\"}");
        await("payment failed", () -> "FAILED".equals(paymentStatus(failed)));
        assertThat(orderStatus(orderId)).isEqualTo("HELD");

        String retry = newPayment(buyer, orderId);
        assertThat(retry).isNotEqualTo(failed);
        complete(buyer, retry, "{\"outcome\":\"SUCCEEDED\"}");
        await("order confirmed", () -> "CONFIRMED".equals(orderStatus(orderId)));
        assertReconciliationOk(event.eventId());
    }

    @Test
    void overdueHoldCannotBePaid() {
        EventFixture event = createOnSaleEvent(5);
        TestHttpClient buyer = buyer("pfd");
        long orderId = holdTicket(buyer, event.firstType());

        makeOverdue(orderId);
        assertThat(createPayment(buyer, orderId).json()).containsEntry("code", "ORDER_EXPIRED");

        expiryJob.runOnce();
        assertThat(orderStatus(orderId)).isEqualTo("EXPIRED");
        Response afterExpiry = createPayment(buyer, orderId);
        assertThat(afterExpiry.status()).isEqualTo(409);
        assertThat(afterExpiry.json()).containsEntry("code", "ORDER_NOT_PAYABLE");
        assertReconciliationOk(event.eventId());
    }

    @Test
    void myOrdersListsTheLatestOrders() {
        EventFixture event = createOnSaleEvent(5);
        TestHttpClient buyer = buyer("pfe");
        long first = holdTicket(buyer, event.firstType());
        long second = holdTicket(buyer, event.firstType());

        Response mine = buyer.get("/api/orders");
        assertThat(mine.status()).isEqualTo(200);
        assertThat(mine.body()).contains("\"id\":" + second).contains("\"id\":" + first);
        assertThat(mine.body().indexOf("\"id\":" + second)).isLessThan(mine.body().indexOf("\"id\":" + first));
    }

    @Test
    void adminHandlesPaymentsThatNeedARefund() {
        EventFixture event = createOnSaleEvent(5);
        TestHttpClient buyer = buyer("pff");
        long orderId = holdTicket(buyer, event.firstType());
        String paymentId = newPayment(buyer, orderId);
        makeOverdue(orderId);
        sendWebhook(eventJson(newEventId(), "payment.succeeded", paymentId, 1000));

        Response list = admin().get("/api/admin/payments?status=REFUND_REQUIRED");
        assertThat(list.status()).isEqualTo(200);
        assertThat(list.body()).contains(paymentId);

        Response refunded = admin().postJson("/api/admin/payments/" + paymentId + "/mark-refunded", null);
        assertThat(refunded.status()).isEqualTo(200);
        assertThat(refunded.json()).containsEntry("status", "REFUNDED").containsEntry("statusReason", "ORDER_EXPIRED");

        Response again = admin().postJson("/api/admin/payments/" + paymentId + "/mark-refunded", null);
        assertThat(again.status()).isEqualTo(409);
        assertThat(again.json()).containsEntry("code", "PAYMENT_NOT_REFUNDABLE");

        assertThat(admin().get("/api/admin/payments?status=NOPE").status()).isEqualTo(400);
        expiryJob.runOnce();
        assertReconciliationOk(event.eventId());
    }

    @Test
    void reconciliationReportsEveryTicketType() {
        EventFixture event = createOnSaleEvent(3, 4);
        holdTicket(buyer("pfg"), event.ticketTypeIds().get(1));

        Response report = admin().get("/api/admin/reconciliation?eventId=" + event.eventId());
        assertThat(report.json()).containsEntry("ok", true).containsEntry("eventId", (int) event.eventId());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> types = (List<Map<String, Object>>) report.json().get("ticketTypes");
        assertThat(types).hasSize(2);
        assertThat(types.get(1)).containsEntry("capacity", 4).containsEntry("available", 3)
                .containsEntry("held", 1).containsEntry("diff", 0);

        assertThat(admin().get("/api/admin/reconciliation?eventId=999999999").status()).isEqualTo(404);
    }
}
