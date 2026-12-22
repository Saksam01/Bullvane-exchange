package dev.bullvane.protocol;

import java.util.List;

/**
 * Everything the engine did with the command {@code (symbol, seq)}, as one record on {@value Topics#EVENTS}.
 *
 * @param events what happened to orders (settled by the order service)
 * @param book   changes to the top {@value #DEPTH} levels of each side caused by this command (used by market
 *               data); applying every message's changes in order to an empty book reproduces the engine's
 *               visible depth exactly
 */
public record EventsMessage(String symbol, long seq, List<EngineEvent> events, List<Level> book) {

    public static final int DEPTH = 20;

    public EventsMessage {
        events = events == null ? List.of() : events;
        book = book == null ? List.of() : book;
    }
}
