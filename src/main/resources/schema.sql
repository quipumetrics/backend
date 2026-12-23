-- Raw submissions. No source address column: the protocol forbids storing it.
-- frugale: nothing expires yet, retention arrives together with the rollups.
CREATE TABLE IF NOT EXISTS submissions (
    id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
    received_at DATETIME        NOT NULL DEFAULT UTC_TIMESTAMP(),
    platform    VARCHAR(32)     NOT NULL,
    service_id  BIGINT          NOT NULL,
    server_uuid UUID            NOT NULL,
    country     CHAR(2)         NULL,
    payload     JSON            NOT NULL,
    INDEX service_time (service_id, received_at),
    INDEX received (received_at)
);
