-- Which index finds one 15 minute window inside a partition of readings? Run against a database that a simulator has
-- filled, so that the late and out-of-order rows are really there:
--   docker compose exec -T postgres psql -U grid -d grid -v partition=reading_p82059 < docs/bench/index.sql
\set ON_ERROR_STOP on
SET max_parallel_workers_per_gather = 0;
DROP TABLE IF EXISTS bench_none, bench_brin, bench_multi, bench_btree;
-- Same rows in the same physical order as the partition.
CREATE TABLE bench_none AS SELECT * FROM :partition;
CREATE TABLE bench_brin AS SELECT * FROM :partition;
CREATE TABLE bench_multi AS SELECT * FROM :partition;
CREATE TABLE bench_btree AS SELECT * FROM :partition;
CREATE INDEX bench_brin_ts ON bench_brin USING brin (ts) WITH (pages_per_range = 32);
CREATE INDEX bench_multi_ts ON bench_multi USING brin (ts timestamptz_minmax_multi_ops) WITH (pages_per_range = 32);
CREATE INDEX bench_btree_ts ON bench_btree (ts);
VACUUM ANALYZE bench_none, bench_brin, bench_multi, bench_btree;

SELECT count(*) AS rows, pg_size_pretty(pg_relation_size('bench_none')) AS heap, min(ts), max(ts) FROM bench_none;
SELECT relname, pg_size_pretty(pg_relation_size(oid)) AS index_size FROM pg_class
 WHERE relname LIKE 'bench%\_ts' ORDER BY relname;

SELECT to_timestamp(extract(epoch FROM min(ts) + (max(ts) - min(ts)) / 2)) AS mid FROM bench_none \gset
\echo '--- one quarter of an hour: no index, BRIN minmax, BRIN minmax-multi, B-tree (each run twice, read the second)'
EXPLAIN (ANALYZE, BUFFERS) SELECT device, rate FROM bench_none WHERE ts >= :'mid' AND ts < timestamptz :'mid' + interval '15 min';
EXPLAIN (ANALYZE, BUFFERS) SELECT device, rate FROM bench_none WHERE ts >= :'mid' AND ts < timestamptz :'mid' + interval '15 min';
EXPLAIN (ANALYZE, BUFFERS) SELECT device, rate FROM bench_brin WHERE ts >= :'mid' AND ts < timestamptz :'mid' + interval '15 min';
EXPLAIN (ANALYZE, BUFFERS) SELECT device, rate FROM bench_brin WHERE ts >= :'mid' AND ts < timestamptz :'mid' + interval '15 min';
EXPLAIN (ANALYZE, BUFFERS) SELECT device, rate FROM bench_multi WHERE ts >= :'mid' AND ts < timestamptz :'mid' + interval '15 min';
EXPLAIN (ANALYZE, BUFFERS) SELECT device, rate FROM bench_multi WHERE ts >= :'mid' AND ts < timestamptz :'mid' + interval '15 min';
EXPLAIN (ANALYZE, BUFFERS) SELECT device, rate FROM bench_btree WHERE ts >= :'mid' AND ts < timestamptz :'mid' + interval '15 min';
EXPLAIN (ANALYZE, BUFFERS) SELECT device, rate FROM bench_btree WHERE ts >= :'mid' AND ts < timestamptz :'mid' + interval '15 min';
DROP TABLE bench_none, bench_brin, bench_multi, bench_btree;

\echo '--- what each index costs to maintain: the same rows inserted into an empty, indexed table (run twice)'
CREATE TABLE ins_brin (LIKE :partition);
CREATE INDEX ON ins_brin USING brin (ts timestamptz_minmax_multi_ops) WITH (pages_per_range = 32, autosummarize = on);
CREATE TABLE ins_btree (LIKE :partition);
CREATE INDEX ON ins_btree (ts);
\timing on
INSERT INTO ins_brin SELECT * FROM :partition;
INSERT INTO ins_btree SELECT * FROM :partition;
TRUNCATE ins_brin, ins_btree;
INSERT INTO ins_brin SELECT * FROM :partition;
INSERT INTO ins_btree SELECT * FROM :partition;
\timing off
DROP TABLE ins_brin, ins_btree;
