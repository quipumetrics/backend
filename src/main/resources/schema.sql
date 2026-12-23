-- Raw submissions. No source address column: the protocol forbids storing it.
-- One partition per UTC day, split out of pmax by the Partitions job.
CREATE TABLE IF NOT EXISTS submissions (
    id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    received_at DATETIME        NOT NULL DEFAULT UTC_TIMESTAMP(),
    platform    VARCHAR(32)     NOT NULL,
    service_id  BIGINT          NOT NULL,
    server_uuid UUID            NOT NULL,
    country     CHAR(2)         NULL,
    payload     JSON            NOT NULL,
    PRIMARY KEY (id, received_at),
    INDEX service_time (service_id, received_at),
    INDEX received (received_at)
)
PARTITION BY RANGE COLUMNS (received_at) (
    PARTITION pmax VALUES LESS THAN (MAXVALUE)
);

-- platform = '' is all platforms together.
CREATE TABLE IF NOT EXISTS rollup_platforms (
    service_id   BIGINT      NOT NULL,
    window_start DATETIME    NOT NULL,
    platform     VARCHAR(32) NOT NULL,
    hosts        BIGINT      NOT NULL,
    submissions  BIGINT      NOT NULL,
    players      BIGINT      NOT NULL,
    PRIMARY KEY (service_id, window_start, platform)
);

-- Built in charts have a '$' prefix, which no custom chart id can contain.
CREATE TABLE IF NOT EXISTS rollup_charts (
    service_id   BIGINT       NOT NULL,
    window_start DATETIME     NOT NULL,
    chart_id     VARCHAR(64)  NOT NULL,
    label        VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_nopad_bin NOT NULL,
    sublabel     VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_nopad_bin NOT NULL,
    value        BIGINT       NOT NULL,
    PRIMARY KEY (service_id, window_start, chart_id, label, sublabel)
);

-- Every submission received before done_until is rolled up.
CREATE TABLE IF NOT EXISTS rollup_state (
    id         TINYINT  NOT NULL PRIMARY KEY,
    done_until DATETIME NOT NULL
);
