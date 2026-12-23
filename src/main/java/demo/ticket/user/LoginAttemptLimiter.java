package demo.ticket.user;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

import demo.ticket.config.DemoProperties;

import org.springframework.stereotype.Component;

/**
 * 規格書第 6.1 節：同一帳號在同一節點，一段時間內失敗太多次就暫時鎖住。
 * 狀態只在本節點記憶體，所以是「每節點」的限制。
 */
@Component
public class LoginAttemptLimiter {

    /** 避免有人用大量亂數帳號把記憶體灌爆。 */
    private static final int MAX_TRACKED_USERNAMES = 10_000;

    private final ConcurrentHashMap<String, Attempts> attempts = new ConcurrentHashMap<>();
    private final int maxFailures;
    private final Duration window;
    private final Duration lockDuration;
    private final Clock clock;

    public LoginAttemptLimiter(DemoProperties properties, Clock clock) {
        DemoProperties.Login login = properties.login();
        this.maxFailures = login.maxFailures();
        this.window = login.window();
        this.lockDuration = login.lockDuration();
        this.clock = clock;
    }

    /** 還要鎖多久；沒鎖就回傳 Duration.ZERO。 */
    public Duration lockRemaining(String username) {
        Attempts entry = attempts.get(key(username));
        if (entry == null) {
            return Duration.ZERO;
        }
        synchronized (entry) {
            Instant now = clock.instant();
            if (entry.lockedUntil != null && now.isBefore(entry.lockedUntil)) {
                return Duration.between(now, entry.lockedUntil);
            }
            return Duration.ZERO;
        }
    }

    public void recordFailure(String username) {
        if (attempts.size() >= MAX_TRACKED_USERNAMES) {
            attempts.clear();
        }
        Attempts entry = attempts.computeIfAbsent(key(username), k -> new Attempts());
        synchronized (entry) {
            Instant now = clock.instant();
            Instant windowStart = now.minus(window);
            while (!entry.failures.isEmpty() && entry.failures.peekFirst().isBefore(windowStart)) {
                entry.failures.pollFirst();
            }
            entry.failures.addLast(now);
            if (entry.failures.size() >= maxFailures) {
                entry.lockedUntil = now.plus(lockDuration);
                entry.failures.clear();
            }
        }
    }

    public void recordSuccess(String username) {
        attempts.remove(key(username));
    }

    private static String key(String username) {
        return username.toLowerCase(Locale.ROOT);
    }

    private static final class Attempts {
        private final Deque<Instant> failures = new ArrayDeque<>();
        private Instant lockedUntil;
    }
}
