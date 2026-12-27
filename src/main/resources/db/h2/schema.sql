CREATE TABLE IF NOT EXISTS stock (
    sku VARCHAR(64) PRIMARY KEY,
    available INT NOT NULL CHECK (available >= 0)
);
CREATE TABLE IF NOT EXISTS reservation (
    id UUID PRIMARY KEY,
    request_key VARCHAR(64) NOT NULL UNIQUE,
    sku VARCHAR(64) NOT NULL REFERENCES stock(sku),
    quantity INT NOT NULL CHECK (quantity BETWEEN 1 AND 10000),
    ttl_seconds INT NOT NULL CHECK (ttl_seconds BETWEEN 1 AND 3600),
    state VARCHAR(12) NOT NULL CHECK (state IN ('HELD','CONFIRMED','CANCELLED','EXPIRED')),
    expires_at TIMESTAMP(6) WITH TIME ZONE NOT NULL
);
CREATE INDEX IF NOT EXISTS reservation_due_v2 ON reservation (state, expires_at, id);
DROP INDEX IF EXISTS reservation_due;
