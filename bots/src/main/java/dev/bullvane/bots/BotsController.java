package dev.bullvane.bots;

import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /v1/bots} for the System Console; {@code PUT /v1/bots/level {"level":"BUSY"}} to change load;
 * {@code POST /v1/bots/shock {"symbol":"INFY","percent":8}} to send the bots chasing a sudden move.
 */
@RestController
@CrossOrigin
class BotsController {

    private final BotRunner runner;

    BotsController(BotRunner runner) {
        this.runner = runner;
    }

    @GetMapping("/v1/bots")
    BotRunner.Status status() {
        return runner.status();
    }

    @PostMapping("/v1/bots/shock")
    ResponseEntity<?> shock(@RequestBody Map<String, Object> body) {
        String symbol = String.valueOf(body.get("symbol")).toUpperCase();
        double percent = body.get("percent") instanceof Number n ? n.doubleValue() : Double.NaN;
        if (Double.isNaN(percent) || Math.abs(percent) > 50) {
            return ResponseEntity.badRequest().body(Map.of("error", Map.of("code", "INVALID_SHOCK", "message", "percent must be between -50 and 50")));
        }
        if (!runner.shock(symbol, percent)) {
            return ResponseEntity.status(404).body(Map.of("error", Map.of("code", "UNKNOWN_SYMBOL", "message", symbol + " is not traded")));
        }
        return ResponseEntity.ok(Map.of("symbol", symbol, "percent", percent));
    }

    @PutMapping("/v1/bots/level")
    ResponseEntity<?> level(@RequestBody Map<String, String> body) {
        try {
            runner.level(Level.valueOf(String.valueOf(body.get("level")).toUpperCase()));
            return ResponseEntity.ok(Map.of("level", runner.level()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", Map.of("code", "INVALID_LEVEL",
                    "message", "level must be OFF, CALM, BUSY or STRESS")));
        }
    }
}
