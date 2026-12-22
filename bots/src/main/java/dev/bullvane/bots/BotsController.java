package dev.bullvane.bots;

import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** {@code GET /v1/bots} for the System Console; {@code PUT /v1/bots/level {"level":"BUSY"}} to change load. */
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
