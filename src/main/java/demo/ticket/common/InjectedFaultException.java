package demo.ticket.common;

/** FaultInjector 刻意丟出的例外，用來驗證回滾與恢復（規格書第 12.2 節）。 */
public class InjectedFaultException extends RuntimeException {

    private final FaultInjector.Point point;

    public InjectedFaultException(FaultInjector.Point point) {
        super("Injected fault at " + point);
        this.point = point;
    }

    public FaultInjector.Point point() {
        return point;
    }
}
