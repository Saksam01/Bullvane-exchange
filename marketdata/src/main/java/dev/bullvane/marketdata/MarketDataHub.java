package dev.bullvane.marketdata;

import dev.bullvane.protocol.Codec;
import dev.bullvane.protocol.EventsMessage;
import dev.bullvane.protocol.Topics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * The single thread that owns all market data state.
 *
 * <p>It reads {@value Topics#EVENTS} from the beginning ({@code read_committed}), so every restart rebuilds
 * books, trades, candles and tickers from the log; nothing is stored elsewhere. Subscriptions, snapshots and
 * REST queries are queued to this thread too. That ordering is the guarantee: a snapshot taken at book
 * sequence n is followed, for that client, by delta n+1 and nothing older.
 *
 * <p><b>Slow clients.</b> Each message is serialised once and offered to every subscriber's queue. A client
 * more than {@code max-backlog} messages behind is switched to conflation: its backlog is dropped, it gets no
 * stream messages, and as soon as its queue drains it receives fresh snapshots of everything it follows
 * (newer state, not every intermediate step). A client still stuck after {@code stuck-timeout-ms} is
 * disconnected with close code 1013 (try again later).
 */
@Component
public class MarketDataHub {

    private static final Logger log = LoggerFactory.getLogger(MarketDataHub.class);
    private static final Pattern SYMBOL = Pattern.compile("[A-Z0-9]{1,16}");
    static final int MAX_CHANNELS = 64;

    private final MdProperties props;
    private final JsonMapper json;
    private final Map<String, SymbolState> symbols = new TreeMap<>();
    private final Map<String, Set<ClientSession>> subscribers = new HashMap<>();
    private final Set<ClientSession> sessions = new HashSet<>();
    private final ConcurrentLinkedQueue<Runnable> requests = new ConcurrentLinkedQueue<>();
    private final Counter events;
    private final Counter conflations;
    private final Counter slowDisconnects;
    private volatile boolean caughtUp;
    private volatile boolean running;
    private volatile int clientCount;
    private volatile long lag;
    private Thread thread;

    MarketDataHub(MdProperties props, JsonMapper json, MeterRegistry metrics) {
        this.props = props;
        this.json = json;
        this.events = metrics.counter("md.events");
        this.conflations = metrics.counter("md.conflations");
        this.slowDisconnects = metrics.counter("md.disconnects.slow");
        metrics.gauge("md.clients", this, h -> h.clientCount);
        metrics.gauge("md.consumer.lag", this, h -> h.lag);
    }

    // ------------------------------------------------------------ called from any thread

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        Topics.ensure(props.kafkaBootstrap());
        running = true;
        thread = Thread.ofPlatform().name("md-hub").start(this::run);
    }

    @PreDestroy
    void stop() throws InterruptedException {
        running = false;
        if (thread != null) {
            thread.join(5_000);
        }
    }

    boolean caughtUp() {
        return caughtUp;
    }

    void connect(ClientSession s) {
        requests.add(() -> {
            sessions.add(s);
            clientCount = sessions.size();
        });
    }

    void disconnect(ClientSession s) {
        requests.add(() -> {
            sessions.remove(s);
            for (String c : s.channels) {
                Set<ClientSession> set = subscribers.get(c);
                if (set != null) {
                    set.remove(s);
                }
            }
            s.channels.clear();
            clientCount = sessions.size();
        });
    }

    void subscribe(ClientSession s, String channel) {
        requests.add(() -> {
            if (!valid(channel)) {
                s.offer(write(Messages.info("error", "message", "Unknown channel: " + channel)));
                return;
            }
            if (s.channels.size() >= MAX_CHANNELS && !s.channels.contains(channel)) {
                s.offer(write(Messages.info("error", "message", "At most " + MAX_CHANNELS + " channels per connection")));
                return;
            }
            s.channels.add(channel);
            subscribers.computeIfAbsent(channel, k -> new HashSet<>()).add(s);
            s.offer(write(Messages.info("subscribed", "channel", channel)));
            if (!s.conflating) {
                s.offer(snapshot(channel));
            }
        });
    }

    void unsubscribe(ClientSession s, String channel) {
        requests.add(() -> {
            s.channels.remove(channel);
            Set<ClientSession> set = subscribers.get(channel);
            if (set != null) {
                set.remove(s);
            }
            s.offer(write(Messages.info("unsubscribed", "channel", channel)));
        });
    }

    /** The client noticed a gap in a book's sequence: send it a fresh snapshot. */
    void resync(ClientSession s, String channel) {
        requests.add(() -> {
            if (s.channels.contains(channel)) {
                s.offer(snapshot(channel));
            }
        });
    }

    /** Runs {@code query} on the hub thread, for REST reads. */
    <T> CompletableFuture<T> query(Function<MarketDataHub, T> query) {
        CompletableFuture<T> f = new CompletableFuture<>();
        requests.add(() -> {
            try {
                f.complete(query.apply(this));
            } catch (RuntimeException e) {
                f.completeExceptionally(e);
            }
        });
        return f;
    }

    // ------------------------------------------------------------ hub thread only

    private void run() {
        try (KafkaConsumer<String, byte[]> c = new KafkaConsumer<>(consumerProps())) {
            List<TopicPartition> parts = c.partitionsFor(Topics.EVENTS).stream()
                    .map(p -> new TopicPartition(Topics.EVENTS, p.partition())).toList();
            c.assign(parts);
            c.seekToBeginning(parts);
            Map<TopicPartition, Long> end = c.endOffsets(parts);
            long started = System.nanoTime();
            long replayed = 0;
            while (running) {
                runRequests();
                for (ConsumerRecord<String, byte[]> r : c.poll(Duration.ofMillis(20))) {
                    onEvents(Codec.events(r.value()), r.timestamp());
                    if (!caughtUp) {
                        replayed++;
                    }
                }
                if (!caughtUp && parts.stream().allMatch(tp -> c.position(tp) >= end.get(tp))) {
                    caughtUp = true;
                    log.info("Market data rebuilt from {} engine events in {} ms; {} symbols",
                            replayed, (System.nanoTime() - started) / 1_000_000, symbols.size());
                }
                housekeeping(System.currentTimeMillis());
                lag = parts.stream().mapToLong(tp -> c.currentLag(tp).orElse(0)).sum();
            }
        } catch (RuntimeException e) {
            log.error("market data hub stopped", e);
        }
    }

    void runRequests() {
        Runnable r;
        while ((r = requests.poll()) != null) {
            r.run();
        }
    }

    /** Applies one engine events record and publishes what changed. */
    void onEvents(EventsMessage m, long timeMs) {
        events.increment();
        SymbolState s = symbols.computeIfAbsent(m.symbol(), SymbolState::new);
        SymbolState.Update u = s.apply(m, timeMs);
        if (!u.book().isEmpty()) {
            publish("book." + s.symbol, Messages.bookDelta(s.symbol, u.bookSeq(), u.book()));
        }
        for (SymbolState.Trade t : u.trades()) {
            publish("trades." + s.symbol, Messages.trade(s.symbol, t));
        }
        u.candles().forEach((interval, candle) -> publish("candles." + s.symbol + "." + interval,
                Messages.candle(s.symbol, interval, candle)));
        if (!u.trades().isEmpty() || u.statusChanged()) {
            publish("tickers", Messages.ticker(s.ticker()));
        }
    }

    private void publish(String channel, Map<String, Object> message) {
        Set<ClientSession> set = subscribers.get(channel);
        if (set == null || set.isEmpty()) {
            return;
        }
        String text = write(message);                                    // serialised once for every subscriber
        long now = System.currentTimeMillis();
        for (ClientSession s : set) {
            if (s.conflating) {
                continue;
            }
            s.offer(text);
            if (s.backlog() > props.maxBacklog()) {
                s.dropBacklog();
                s.conflating = true;
                s.conflatingSince = now;
                conflations.increment();
            }
        }
    }

    /** Recovers clients that caught up, and drops clients that stayed stuck. */
    void housekeeping(long now) {
        List<ClientSession> stuck = new ArrayList<>();
        for (ClientSession s : sessions) {
            if (!s.conflating) {
                continue;
            }
            if (s.idle()) {
                s.conflating = false;
                for (String c : s.channels) {
                    s.offer(snapshot(c));
                }
            } else if (now - s.conflatingSince > props.stuckTimeoutMs()) {
                stuck.add(s);
            }
        }
        for (ClientSession s : stuck) {
            slowDisconnects.increment();
            s.close(1013, "Too slow: reconnect and resubscribe");
            disconnect(s);
        }
    }

    private String snapshot(String channel) {
        if (channel.equals("tickers")) {
            return write(Messages.tickersSnapshot(symbols.values()));
        }
        String[] p = channel.split("\\.");
        SymbolState s = symbols.computeIfAbsent(p[1], SymbolState::new);
        return switch (p[0]) {
            case "book" -> write(Messages.bookSnapshot(s));
            case "trades" -> write(Messages.tradesSnapshot(s));
            default -> write(Messages.candlesSnapshot(s, p[2]));
        };
    }

    static boolean valid(String channel) {
        if (channel == null) {
            return false;
        }
        if (channel.equals("tickers")) {
            return true;
        }
        String[] p = channel.split("\\.");
        if (p.length < 2 || !SYMBOL.matcher(p[1]).matches()) {
            return false;
        }
        return switch (p[0]) {
            case "book", "trades" -> p.length == 2;
            case "candles" -> p.length == 3 && SymbolState.INTERVALS.containsKey(p[2]);
            default -> false;
        };
    }

    SymbolState symbol(String name) {
        return symbols.get(name);
    }

    Iterable<SymbolState> allSymbols() {
        return symbols.values();
    }

    String write(Object message) {
        return json.writeValueAsString(message);
    }

    private Properties consumerProps() {
        Properties p = new Properties();
        p.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, props.kafkaBootstrap());
        p.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");     // never shows an aborted engine batch
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        p.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, "2000");
        p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        return p;
    }
}
