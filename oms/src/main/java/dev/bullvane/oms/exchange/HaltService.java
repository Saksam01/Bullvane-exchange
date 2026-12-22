package dev.bullvane.oms.exchange;

import dev.bullvane.oms.common.ApiException;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sends HALT and RESUME commands. They go through the outbox and the command log like orders, so the engine
 * sees them in sequence and a replay reproduces them. The engine decides: halting a halted symbol, or
 * resuming one that is trading, does nothing.
 *
 * <p>A price-band halt (tripped by the engine itself) gets a {@code halted_until} from settlement. Once it
 * passes, {@link #resumeExpired} sends RESUME. Clearing {@code halted_until} in the same transaction means
 * it is sent once.
 */
@Service
public class HaltService {

    private static final Logger log = LoggerFactory.getLogger(HaltService.class);

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final CommandBus bus;

    HaltService(JdbcClient db, TransactionTemplate tx, CommandBus bus) {
        this.db = db;
        this.tx = tx;
        this.bus = bus;
    }

    /** Asks the engine to halt the symbol; returns the command's sequence number. */
    public long halt(String symbol) {
        return send(symbol, "HALT");
    }

    public long resume(String symbol) {
        return send(symbol, "RESUME");
    }

    @Scheduled(fixedDelay = 1_000, initialDelay = 2_000)
    void resumeExpired() {
        List<String> due = tx.execute(status -> {
            List<String> symbols = db.sql("""
                            UPDATE symbols SET halted_until = NULL
                            WHERE status = 'HALTED' AND halted_until <= now() RETURNING symbol""")
                    .query(String.class).list();
            symbols.forEach(s -> append(s, "RESUME"));
            return symbols;
        });
        if (due != null && !due.isEmpty()) {
            log.info("Halt expired, resuming {}", due);
        }
    }

    private long send(String symbol, String command) {
        Long seq = tx.execute(status -> {
            if (db.sql("SELECT COUNT(*) FROM symbols WHERE symbol = ?").param(symbol).query(Long.class).single() == 0) {
                throw ApiException.notFound("Symbol " + symbol + " not found");
            }
            return append(symbol, command);
        });
        log.info("{} {} sent as seq {}", command, symbol, seq);
        return seq;
    }

    private long append(String symbol, String command) {
        long seq = db.sql("UPDATE symbol_sequences SET next_seq = next_seq + 1 WHERE symbol = ? RETURNING next_seq - 1")
                .param(symbol).query(Long.class).single();
        db.sql("INSERT INTO outbox (symbol, seq, command) VALUES (?, ?, ?)").params(symbol, seq, command).update();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                bus.wake();
            }
        });
        return seq;
    }
}
