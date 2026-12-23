package demo.ticket.health;

import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 規格書第 6.1 節：給 ALB 的健康檢查。應用啟動完成就回 200；
 * 刻意不檢查 DB，避免共用 DB 故障時 ALB 把所有節點同時判定為不健康。
 */
@RestController
public class HealthController {

    private final AtomicBoolean ready = new AtomicBoolean();

    @EventListener(ApplicationReadyEvent.class)
    void onReady() {
        ready.set(true);
    }

    /** 不限制 Accept 標頭：不管呼叫端要什麼格式，都回純文字。 */
    @GetMapping("/health")
    ResponseEntity<String> health() {
        return ResponseEntity.status(ready.get() ? 200 : 503)
                .contentType(MediaType.TEXT_PLAIN)
                .body(ready.get() ? "ok" : "starting");
    }
}
