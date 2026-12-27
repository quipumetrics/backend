-- id is the GitHub user id.
CREATE TABLE IF NOT EXISTS users (
    id    BIGINT      NOT NULL PRIMARY KEY,
    login VARCHAR(39) NOT NULL
);

CREATE TABLE IF NOT EXISTS services (
    -- A random 8 digit number drawn by the application.
    id         BIGINT      NOT NULL PRIMARY KEY,
    owner_id   BIGINT      NOT NULL,
    name       VARCHAR(32) CHARACTER SET utf8mb4 NOT NULL,
    visibility ENUM('private', 'unlisted', 'public') NOT NULL,
    created_at DATETIME    NOT NULL DEFAULT UTC_TIMESTAMP(),
    -- Set while the owner waits for an administrator to delete the service.
    deletion_requested_at DATETIME NULL,
    UNIQUE (owner_id, name)
);

-- The custom charts a service has registered.
CREATE TABLE IF NOT EXISTS service_charts (
    service_id BIGINT      NOT NULL,
    chart_id   VARCHAR(64) NOT NULL,
    position   INT         NOT NULL,
    title      VARCHAR(48) CHARACTER SET utf8mb4 NOT NULL,
    type       VARCHAR(16) NOT NULL,
    visible    BOOLEAN     NOT NULL,
    PRIMARY KEY (service_id, chart_id)
);

-- bStats plugin ids linked to a service, pending until approved_at is set. No bStats figures.
CREATE TABLE IF NOT EXISTS bstats_links (
    service_id   BIGINT   NOT NULL,
    bstats_id    INT      NOT NULL,
    requested_at DATETIME NOT NULL DEFAULT UTC_TIMESTAMP(),
    approved_at  DATETIME NULL,
    PRIMARY KEY (service_id, bstats_id),
    INDEX (bstats_id)
);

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

-- platform = '' is all platforms together. '$server', '$proxy', '$mod' and '$other' are
-- the families, each with the distinct hosts of its platforms.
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
-- Values are additive over platforms, so totals are summed when read.
CREATE TABLE IF NOT EXISTS rollup_charts (
    service_id   BIGINT       NOT NULL,
    window_start DATETIME     NOT NULL,
    chart_id     VARCHAR(64)  NOT NULL,
    platform     VARCHAR(32)  NOT NULL,
    label        VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_nopad_bin NOT NULL,
    sublabel     VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_nopad_bin NOT NULL,
    value        BIGINT       NOT NULL,
    PRIMARY KEY (service_id, chart_id, window_start, platform, label, sublabel)
);

-- Every submission received before done_until is rolled up.
CREATE TABLE IF NOT EXISTS rollup_state (
    id         TINYINT  NOT NULL PRIMARY KEY,
    done_until DATETIME NOT NULL
);
