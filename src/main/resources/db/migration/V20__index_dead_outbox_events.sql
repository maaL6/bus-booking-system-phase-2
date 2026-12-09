SET LOCAL statement_timeout = 0;
SET LOCAL lock_timeout = '5s';

-- busbooking_outbox_dead (OutboxMetrics) counts DEAD rows on every scrape; PUBLISHED rows pile up
-- forever, so without this partial index the count would become a full scan of the table.
CREATE INDEX idx_outbox_events_dead
    ON outbox_events (id)
    WHERE status = 'DEAD';
