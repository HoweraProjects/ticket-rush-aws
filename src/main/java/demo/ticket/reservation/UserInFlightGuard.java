package demo.ticket.reservation;

import java.util.concurrent.ConcurrentHashMap;

import demo.ticket.config.DemoProperties;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 規格書第 3.1 節第 ③ 步：同一使用者在本節點同時進行中的搶票請求上限，擋連點與腳本洗請求。
 * 只看本節點，所以同一帳號打到不同節點時，上限是「每節點」計算。
 */
@Component
public class UserInFlightGuard {

    private final int maxPerUser;
    private final ConcurrentHashMap<Long, Integer> inFlight = new ConcurrentHashMap<>();

    @Autowired
    public UserInFlightGuard(DemoProperties properties) {
        this(properties.admission().perUserInFlight());
    }

    UserInFlightGuard(int maxPerUser) {
        this.maxPerUser = maxPerUser;
    }

    /** 成功回傳 true；呼叫端必須在 finally 呼叫 release()。 */
    public boolean tryEnter(long userId) {
        boolean[] entered = {false};
        inFlight.compute(userId, (id, count) -> {
            int current = count == null ? 0 : count;
            if (current >= maxPerUser) {
                return count;
            }
            entered[0] = true;
            return current + 1;
        });
        return entered[0];
    }

    public void release(long userId) {
        inFlight.computeIfPresent(userId, (id, count) -> count <= 1 ? null : count - 1);
    }

    public int usersInFlight() {
        return inFlight.size();
    }
}
