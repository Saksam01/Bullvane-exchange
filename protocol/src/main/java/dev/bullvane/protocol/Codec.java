package dev.bullvane.protocol;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** JSON encoding for messages on the wire. Readable in the Redpanda console, easy to debug. */
public final class Codec {

    private static final JsonMapper JSON = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)     // newer producers may add fields
            .build();

    private Codec() {
    }

    public static byte[] encode(Object message) {
        return JSON.writeValueAsBytes(message);
    }

    public static CommandMessage command(byte[] bytes) {
        return JSON.readValue(bytes, CommandMessage.class);
    }

    public static EventsMessage events(byte[] bytes) {
        return JSON.readValue(bytes, EventsMessage.class);
    }

    public static SnapshotMessage snapshot(byte[] bytes) {
        return JSON.readValue(bytes, SnapshotMessage.class);
    }
}
