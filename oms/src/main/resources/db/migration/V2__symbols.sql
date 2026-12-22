-- Simulated listings. Reference prices in ticks of Rs 0.05 (1,561.30 = 31,226 ticks).
INSERT INTO symbols (symbol, name, ref_price_ticks) VALUES
    ('INFY',       'Infosys Ltd',                 31226),
    ('TCS',        'Tata Consultancy Services',   78173),
    ('RELIANCE',   'Reliance Industries',         58284),
    ('HDFCBANK',   'HDFC Bank',                   33056),
    ('ITC',        'ITC Ltd',                      8765),
    ('SBIN',       'State Bank of India',         16248),
    ('WIPRO',      'Wipro Ltd',                    9443),
    ('BHARTIARTL', 'Bharti Airtel',               25698),
    ('TATAPOWER',  'Tata Power',                   7772),
    ('ONGC',       'Oil and Natural Gas Corp',     5427);

INSERT INTO symbol_sequences (symbol) SELECT symbol FROM symbols;
INSERT INTO settlement_progress (symbol) SELECT symbol FROM symbols;
