-- The registry, loaded once from the generated city.
CREATE TABLE meter (
    device   int      PRIMARY KEY,
    building int      NOT NULL,          -- -1 for a district's feeder and inlet
    district smallint NOT NULL,
    gateway  smallint NOT NULL,
    kind     smallint NOT NULL
);
CREATE INDEX meter_building ON meter (building, kind);

-- A reading is (device, seq) and nothing else. This table says which have arrived, whether in time or too late; a
-- partitioned table of readings cannot say it, because its key has to contain the partition column. Sequence first, so
-- that new rows go to one end of the index; rows are deleted when the readings they guard are.
CREATE TABLE reading_identity (
    device int         NOT NULL,
    seq    bigint      NOT NULL,
    ts     timestamptz NOT NULL,
    PRIMARY KEY (seq, device)
);
CREATE INDEX reading_identity_ts ON reading_identity USING brin (ts);

-- Raw readings, partitioned by event time.
CREATE TABLE reading (
    device   int         NOT NULL,
    seq      bigint      NOT NULL,
    ts       timestamptz NOT NULL,
    register bigint      NOT NULL,
    rate     int         NOT NULL,
    battery  smallint    NOT NULL,
    -- ts before seq, so that one device's readings of one period are found without reading the rest of its history.
    PRIMARY KEY (device, ts, seq)
) PARTITION BY RANGE (ts);

-- Finds a window inside a partition. BRIN would be 300 to 800 times smaller, but 1 % of readings arrive hours late and
-- land in every block range (docs/bench/index.sql compares them).
CREATE INDEX reading_ts ON reading (ts);

-- Rollups per building and kind: 1 minute, then 15 minutes, then a day, each computed from the level below.
CREATE TABLE usage_minute (
    minute   timestamptz NOT NULL,
    building int         NOT NULL,
    kind     smallint    NOT NULL,
    readings int         NOT NULL,
    rate_sum bigint      NOT NULL,
    PRIMARY KEY (minute, building, kind)
) PARTITION BY RANGE (minute);

CREATE TABLE usage_quarter (
    quarter  timestamptz NOT NULL,
    building int         NOT NULL,
    kind     smallint    NOT NULL,
    readings int         NOT NULL,
    rate_sum bigint      NOT NULL,
    PRIMARY KEY (quarter, building, kind)
) PARTITION BY RANGE (quarter);

CREATE TABLE usage_day (
    day      timestamptz NOT NULL,
    building int         NOT NULL,
    kind     smallint    NOT NULL,
    readings int         NOT NULL,
    rate_sum bigint      NOT NULL,
    PRIMARY KEY (day, building, kind)
);

-- Minutes that already had been rolled up when a late reading arrived for them. A log with repeats, on purpose: with
-- a unique key, a writer would wait for every other transaction that holds the same minute, including the rollup.
CREATE TABLE dirty_minute (
    minute   timestamptz NOT NULL,
    building int         NOT NULL,
    kind     smallint    NOT NULL
);

-- Readings older than the allowed lateness: kept, counted, never rolled up.
CREATE TABLE late_reading (
    device   int         NOT NULL,
    seq      bigint      NOT NULL,
    ts       timestamptz NOT NULL,
    register bigint      NOT NULL,
    rate     int         NOT NULL,
    PRIMARY KEY (device, seq)
);

-- A bounded sample of payloads that could not be accepted.
CREATE TABLE rejected (
    id     bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    reason text NOT NULL,
    sample text NOT NULL
);

-- closed_until: the barrier that decides what counts as late. rolled_until, detected_until: how far the followers got.
CREATE TABLE window_state (
    id             boolean PRIMARY KEY DEFAULT true CHECK (id),
    closed_until   timestamptz,
    rolled_until   timestamptz,
    detected_until timestamptz
);
INSERT INTO window_state (id) VALUES (true);

-- Per gateway: the publications that are committed. All numbers up to upto, plus those in above; confirmed is how
-- many. Credit is granted against it, so it is written with the readings and survives a restart.
CREATE TABLE gateway_flow (
    gateway   int      PRIMARY KEY,
    session   bigint   NOT NULL,
    upto      bigint   NOT NULL,
    confirmed bigint   NOT NULL,
    above     bigint[] NOT NULL
);

-- Counts the declarations that outstanding publications are gone for good.
CREATE TABLE flow_losses (
    id     boolean PRIMARY KEY DEFAULT true CHECK (id),
    losses bigint  NOT NULL DEFAULT 0
);
INSERT INTO flow_losses (id) VALUES (true);

-- The consumers that have subscribed: a broker that does not remember one of them has lost its queue.
CREATE TABLE consumer_session (
    consumer int PRIMARY KEY
);

-- One row per writer, updated in the same transaction as the readings it counts, so the counts survive a crash.
CREATE TABLE ingest_ledger (
    writer      int    PRIMARY KEY,
    deliveries  bigint NOT NULL DEFAULT 0,
    stored      bigint NOT NULL DEFAULT 0,
    duplicate   bigint NOT NULL DEFAULT 0,
    late_merged bigint NOT NULL DEFAULT 0,
    too_late    bigint NOT NULL DEFAULT 0,
    rejected    bigint NOT NULL DEFAULT 0
);

CREATE TABLE alarm (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    type         text             NOT NULL,
    subject_kind text             NOT NULL,
    subject      int              NOT NULL,
    opened_at    timestamptz      NOT NULL,   -- end of the window in which the alarm was raised (event time)
    last_seen_at timestamptz      NOT NULL,
    closed_at    timestamptz,
    value        double precision NOT NULL,
    expected     double precision NOT NULL
);
CREATE UNIQUE INDEX alarm_open ON alarm (type, subject_kind, subject) WHERE closed_at IS NULL;
