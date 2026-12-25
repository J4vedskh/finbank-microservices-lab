ALTER TABLE payment_outbox_event
    ADD COLUMN trace_parent VARCHAR(55) NULL;
