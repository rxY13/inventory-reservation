CREATE TABLE stock (
    sku VARCHAR(64) PRIMARY KEY,
    available INT NOT NULL CHECK (available >= 0)
);
CREATE TABLE reservation (
    id UUID PRIMARY KEY,
    request_key VARCHAR(64) NOT NULL UNIQUE,
    sku VARCHAR(64) NOT NULL REFERENCES stock(sku),
    quantity INT NOT NULL CHECK (quantity BETWEEN 1 AND 10000),
    ttl_seconds INT NOT NULL CHECK (ttl_seconds BETWEEN 1 AND 3600),
    state VARCHAR(12) NOT NULL CHECK (state IN ('HELD','CONFIRMED','CANCELLED','EXPIRED')),
    expires_at TIMESTAMP(6) WITH TIME ZONE NOT NULL
);

-- Synthetic seed, installed once in this dedicated local database.
INSERT INTO stock (sku, available) VALUES ('notebook', 5), ('pen', 5);
