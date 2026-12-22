package dev.bullvane.oms.api;

import dev.bullvane.oms.api.Dtos.OrderView;
import dev.bullvane.oms.auth.CurrentUser;
import dev.bullvane.oms.orders.OrderService;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class OrderController {

    private final OrderService orders;

    OrderController(OrderService orders) {
        this.orders = orders;
    }

    /**
     * Places an order. Requires an {@code Idempotency-Key} header: retrying with the same key returns
     * the original response (same status and body) instead of placing a second order.
     */
    @PostMapping("/v1/orders")
    ResponseEntity<String> place(@AuthenticationPrincipal Jwt jwt,
                                 @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                 @Valid @RequestBody Dtos.PlaceOrderRequest req) {
        OrderService.Result r = orders.place(CurrentUser.id(jwt), key, req);
        return ResponseEntity.status(r.status()).contentType(MediaType.APPLICATION_JSON).body(r.body());
    }

    /** Asks the engine to cancel. Returns 202: the order may still fill before the cancel is matched. */
    @DeleteMapping("/v1/orders/{id}")
    ResponseEntity<OrderView> cancel(@AuthenticationPrincipal Jwt jwt, @PathVariable long id) {
        return ResponseEntity.accepted().body(orders.cancel(CurrentUser.id(jwt), id));
    }

    @GetMapping("/v1/orders/{id}")
    OrderView get(@AuthenticationPrincipal Jwt jwt, @PathVariable long id) {
        return orders.get(CurrentUser.id(jwt), id);
    }

    @GetMapping("/v1/orders")
    List<OrderView> list(@AuthenticationPrincipal Jwt jwt,
                         @RequestParam(defaultValue = "false") boolean open,
                         @RequestParam(required = false) String symbol,
                         @RequestParam(defaultValue = "100") int limit) {
        return orders.list(CurrentUser.id(jwt), open, symbol, Math.clamp(limit, 1, 500));
    }
}
