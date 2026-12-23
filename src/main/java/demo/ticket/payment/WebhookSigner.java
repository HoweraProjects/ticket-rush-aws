package demo.ticket.payment;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import demo.ticket.config.DemoProperties;

import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/** 規格書第 7 節：X-Sim-Signature = hex(HMAC-SHA256(webhookSecret, 原始本體))。 */
@Component
public class WebhookSigner {

    public static final String HEADER = "X-Sim-Signature";
    private static final String ALGORITHM = "HmacSHA256";

    private final SecretKeySpec key;

    public WebhookSigner(DemoProperties properties) {
        String secret = properties.webhook().secret();
        if (!StringUtils.hasText(secret)) {
            throw new IllegalStateException("demo.webhook.secret (DEMO_WEBHOOK_SECRET) must be set");
        }
        this.key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), ALGORITHM);
    }

    public String sign(String body) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 以固定時間比較，避免從回應時間猜出簽章。 */
    public boolean verify(String body, String signature) {
        if (signature == null || body == null) {
            return false;
        }
        byte[] expected = sign(body).getBytes(StandardCharsets.US_ASCII);
        byte[] actual = signature.trim().toLowerCase().getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(expected, actual);
    }
}
