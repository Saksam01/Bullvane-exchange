package dev.bullvane.oms.api;

import dev.bullvane.oms.common.ApiException;
import dev.bullvane.oms.config.BullvaneProperties;
import dev.bullvane.oms.exchange.HaltService;
import dev.bullvane.oms.exchange.Invariants;
import dev.bullvane.oms.exchange.OutboxRelay;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/** Operator view: engine state, invariant checks, and the crash-and-rebuild demo. */
@RestController
class SystemController {

    private final ObjectProvider<OutboxRelay> relay;
    private final Invariants invariants;
    private final BullvaneProperties.Exchange exchange;
    private final HaltService halts;
    private final RestClient http = RestClient.create();

    SystemController(ObjectProvider<OutboxRelay> relay, Invariants invariants, BullvaneProperties props, HaltService halts) {
        this.halts = halts;
        this.relay = relay;
        this.invariants = invariants;
        this.exchange = props.exchange();
    }

    /** In embedded mode the engines are in this process; in Kafka mode, asks the engine service. */
    @GetMapping("/v1/system/engines")
    ResponseEntity<?> engines() {
        OutboxRelay local = relay.getIfAvailable();
        if (local != null) {
            return ResponseEntity.ok(local.status());
        }
        try {
            String body = http.get().uri(exchange.engineStatusUrl()).retrieve().body(String.class);
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
        } catch (RestClientException e) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "ENGINE_UNREACHABLE", "Engine service is not responding");
        }
    }

    @GetMapping("/v1/system/invariants")
    ResponseEntity<Invariants.Report> invariants() {
        Invariants.Report r = invariants.check();
        return ResponseEntity.status(r.ok() ? 200 : 500).body(r);
    }

    /** Embedded mode only: throws away the symbol's in-memory book and rebuilds it from the command log. */
    @PostMapping("/v1/admin/engines/{symbol}/crash")
    ResponseEntity<Void> crash(@PathVariable String symbol) {
        OutboxRelay local = relay.getIfAvailable();
        if (local == null) {
            throw ApiException.unprocessable("KILL_THE_PROCESS", "In Kafka mode, kill the engine service process instead");
        }
        local.crash(symbol.toUpperCase());
        return ResponseEntity.accepted().build();
    }

    /** Halts trading in the symbol until an admin resumes it. Sent to the engine as a sequenced command. */
    @PostMapping("/v1/admin/symbols/{symbol}/halt")
    ResponseEntity<Map<String, Object>> halt(@PathVariable String symbol) {
        String s = symbol.toUpperCase();
        return ResponseEntity.accepted().body(Map.of("symbol", s, "command", "HALT", "seq", halts.halt(s)));
    }

    @PostMapping("/v1/admin/symbols/{symbol}/resume")
    ResponseEntity<Map<String, Object>> resume(@PathVariable String symbol) {
        String s = symbol.toUpperCase();
        return ResponseEntity.accepted().body(Map.of("symbol", s, "command", "RESUME", "seq", halts.resume(s)));
    }
}
