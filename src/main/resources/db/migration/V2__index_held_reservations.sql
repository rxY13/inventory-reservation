CREATE INDEX reservation_due ON reservation (expires_at, id) WHERE state = 'HELD';
