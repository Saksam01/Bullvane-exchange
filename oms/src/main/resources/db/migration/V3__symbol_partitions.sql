-- Each symbol owns one partition of the Kafka command and event topics, so one engine thread owns it.
ALTER TABLE symbols ADD COLUMN partition_no INT UNIQUE CHECK (partition_no >= 0);
UPDATE symbols s SET partition_no = n.rn - 1
FROM (SELECT symbol, row_number() OVER (ORDER BY symbol) AS rn FROM symbols) n
WHERE n.symbol = s.symbol;
ALTER TABLE symbols ALTER COLUMN partition_no SET NOT NULL;
