package dev.bullvane.protocol;

import java.util.List;

/** Everything the engine did with the command {@code (symbol, seq)}, as one record on {@value Topics#EVENTS}. */
public record EventsMessage(String symbol, long seq, List<EngineEvent> events) {
}
