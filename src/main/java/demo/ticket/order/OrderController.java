package demo.ticket.order;

import java.util.List;

import demo.ticket.common.ApiException;
import demo.ticket.common.ErrorCode;
import demo.ticket.order.OrderModels.OrderRow;
import demo.ticket.order.OrderModels.OrderView;
import demo.ticket.user.CurrentUser;
import demo.ticket.user.Role;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** 規格書第 6.1 節：我的訂單、單筆訂單的目前狀態。讀不到別人的訂單一律回 404。 */
@RestController
public class OrderController {

    private static final int MY_ORDERS_LIMIT = 20;

    private final OrderRepository orders;

    public OrderController(OrderRepository orders) {
        this.orders = orders;
    }

    @GetMapping("/api/orders")
    List<OrderView> myOrders(@AuthenticationPrincipal CurrentUser user) {
        return orders.findLatestForUser(user.id(), MY_ORDERS_LIMIT).stream()
                .map(row -> OrderView.of(row, orders.findPayments(row.id())))
                .toList();
    }

    @GetMapping("/api/orders/{id}")
    OrderView order(@AuthenticationPrincipal CurrentUser user, @PathVariable long id) {
        OrderRow row = orders.findById(id)
                .filter(order -> order.userId() == user.id() || user.role() == Role.ADMIN)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
        return OrderView.of(row, orders.findPayments(row.id()));
    }
}
