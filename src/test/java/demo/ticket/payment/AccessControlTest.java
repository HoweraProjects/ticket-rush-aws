package demo.ticket.payment;

import java.util.List;

import demo.ticket.support.AbstractPaymentTest;
import demo.ticket.support.TestHttpClient;
import demo.ticket.support.TestHttpClient.Response;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** C11：讀寫他人的訂單與付款、一般帳號呼叫管理 API、一般帳號使用模擬金流的測試選項。 */
class AccessControlTest extends AbstractPaymentTest {

    @Test
    void c11_buyersCannotSeeOrTouchOtherBuyersOrdersAndPayments() {
        EventFixture event = createOnSaleEvent(5);
        TestHttpClient owner = buyer("aca");
        TestHttpClient stranger = buyer("acb");
        long orderId = holdTicket(owner, event.firstType());

        assertThat(stranger.get("/api/orders/" + orderId).status()).isEqualTo(404);
        assertThat(createPayment(stranger, orderId).status()).isEqualTo(404);

        String paymentId = newPayment(owner, orderId);
        assertThat(stranger.get("/api/payments/" + paymentId).status()).isEqualTo(404);
        assertThat(complete(stranger, paymentId, "{\"outcome\":\"SUCCEEDED\"}").status()).isEqualTo(404);
        assertThat(stranger.get("/api/orders").body()).doesNotContain("\"id\":" + orderId + ",");

        assertThat(owner.get("/api/orders/" + orderId).status()).isEqualTo(200);
        assertThat(owner.get("/api/payments/" + paymentId).status()).isEqualTo(200);
        assertThat(admin().get("/api/orders/" + orderId).status()).isEqualTo(200);
        assertThat(admin().get("/api/payments/" + paymentId).status()).isEqualTo(200);

        assertThat(paymentStatus(paymentId)).isEqualTo("PENDING");
        assertThat(orderStatus(orderId)).isEqualTo("HELD");
    }

    @Test
    void c11_testOptionsOfTheSimulatedProviderAreAdminOnly() {
        EventFixture event = createOnSaleEvent(5);
        TestHttpClient owner = buyer("acc");
        String paymentId = newPayment(owner, holdTicket(owner, event.firstType()));

        for (String options : List.of(
                "{\"outcome\":\"SUCCEEDED\",\"delaySeconds\":5}",
                "{\"outcome\":\"SUCCEEDED\",\"duplicateCount\":2}",
                "{\"outcome\":\"SUCCEEDED\",\"extraEventWithNewId\":true}",
                "{\"outcome\":\"SUCCEEDED\",\"tamperAmount\":true}")) {
            Response response = complete(owner, paymentId, options);
            assertThat(response.status()).as(options).isEqualTo(403);
            assertThat(response.json()).containsEntry("code", "FORBIDDEN");
        }
        sleep(200);
        assertThat(eventOutcomes(paymentId)).isEmpty();
        assertThat(paymentStatus(paymentId)).isEqualTo("PENDING");
    }

    @Test
    void c11_buyersCannotCallAdminApis() {
        EventFixture event = createOnSaleEvent(5);
        TestHttpClient buyer = buyer("acd");
        String paymentId = newPayment(buyer, holdTicket(buyer, event.firstType()));

        assertThat(buyer.get("/api/admin/reconciliation?eventId=" + event.eventId()).status()).isEqualTo(403);
        assertThat(buyer.get("/api/admin/payments").status()).isEqualTo(403);
        assertThat(buyer.get("/api/admin/runtime").status()).isEqualTo(403);
        assertThat(buyer.postJson("/api/admin/payments/" + paymentId + "/mark-refunded", null).status())
                .isEqualTo(403);
        assertThat(buyer.postJson("/api/admin/events/" + event.eventId() + "/close", null).status()).isEqualTo(403);
        assertThat(paymentStatus(paymentId)).isEqualTo("PENDING");
    }

    @Test
    void anonymousUsersCannotReachOrdersOrPayments() {
        TestHttpClient anonymous = newClient();

        assertThat(anonymous.get("/api/orders").status()).isEqualTo(401);
        assertThat(anonymous.get("/api/orders/1").status()).isEqualTo(401);
        assertThat(anonymous.postJson("/sim-provider/payments/00000000-0000-0000-0000-000000000000/complete",
                "{\"outcome\":\"SUCCEEDED\"}").status()).isEqualTo(401);
    }
}
