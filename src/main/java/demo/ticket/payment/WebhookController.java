package demo.ticket.payment;

import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import demo.ticket.common.ApiException;
import demo.ticket.common.ErrorCode;
import demo.ticket.payment.PaymentService.WebhookEvent;

import org.springframework.boot.json.JsonParserFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * 規格書第 5.3 節：金流回呼。先驗 HMAC 簽章，再解析內容；以 webhook 為準更新訂單。
 * 回 2xx 代表已處理（含重複事件），模擬金流收到非 2xx 才會重送。
 */
@RestController
public class WebhookController {

    private static final Pattern EVENT_ID = Pattern.compile("[A-Za-z0-9_-]{1,100}");

    private final WebhookSigner signer;
    private final PaymentService payments;

    public WebhookController(WebhookSigner signer, PaymentService payments) {
        this.signer = signer;
        this.payments = payments;
    }

    @PostMapping("/api/payment-webhooks")
    Map<String, String> receive(@RequestHeader(value = WebhookSigner.HEADER, required = false) String signature,
            @RequestBody String body) {
        if (!signer.verify(body, signature)) {
            throw new ApiException(ErrorCode.BAD_SIGNATURE);
        }
        return Map.of("result", payments.handleWebhook(parse(body)));
    }

    private static WebhookEvent parse(String body) {
        try {
            Map<String, Object> json = JsonParserFactory.getJsonParser().parseMap(body);
            String eventId = (String) json.get("eventId");
            String type = (String) json.get("type");
            String currency = (String) json.get("currency");
            Number amount = (Number) json.get("amount");
            UUID paymentId = UUID.fromString((String) json.get("paymentId"));
            boolean validType = WebhookDecision.SUCCEEDED.equals(type) || WebhookDecision.FAILED.equals(type);
            if (eventId == null || !EVENT_ID.matcher(eventId).matches() || !validType || amount == null
                    || currency == null || currency.length() != 3) {
                throw new ApiException(ErrorCode.VALIDATION_ERROR);
            }
            return new WebhookEvent(eventId, type, paymentId, amount.intValue(), currency);
        } catch (ClassCastException | IllegalArgumentException | NullPointerException e) {
            // JSON 格式錯誤（JsonParseException 是 IllegalArgumentException 的子類別）、型別不符、缺欄位
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
    }
}
