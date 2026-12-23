package demo.ticket.common;

import com.fasterxml.jackson.annotation.JsonInclude;

/** 錯誤回應格式：{"code":"…","message":"…","reason":"…","requestId":"…","nodeId":"…"}；reason 只在有細分原因時出現。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ApiError(String code, String message, String reason, String requestId, String nodeId) {

    /** 給 Security handler 這類拿不到 MVC 訊息轉換器的地方直接寫出 JSON。 */
    public String toJson() {
        StringBuilder sb = new StringBuilder("{\"code\":").append(quote(code))
                .append(",\"message\":").append(quote(message));
        if (reason != null) {
            sb.append(",\"reason\":").append(quote(reason));
        }
        return sb.append(",\"requestId\":").append(quote(requestId))
                .append(",\"nodeId\":").append(quote(nodeId)).append('}').toString();
    }

    private static String quote(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(value.length() + 2).append('"');
        for (char c : value.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }
}
