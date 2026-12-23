# Meter Grid

Fifty thousand simulated smart meters report every five seconds; find the broken, the lying and the leaking ones while
the data is still warm.

![The town in the morning with its open alarms](docs/screenshot.jpg)

**Live demo:** <https://www.umut-karadurmus.com/projects/meter-grid> (plays a recording of a real run)

## The problem

Meters report far more than anyone reads. Messages arrive twice, hours late or not at all, clocks drift, and a burst can
outrun the database. In that stream a stuck meter, a tampered one and a leaking pipe look like ordinary numbers. And a
pipeline that drops under load without saying so makes every conclusion drawn from it doubtful.

## What it does

- A simulated town: 12 districts, 2,400 buildings, 50,304 electricity and water meters behind 96 gateways, with daily
  curves, weather, drifting clocks, repeats, late and lost messages, and seven kinds of fault.
- Ingest over MQTT into partitioned PostgreSQL, acknowledged only after commit, idempotent, with back-pressure all the
  way to the gateways and a ledger that accounts for every reading.
- Event-time windows with hand-written watermarks, rollups from one minute to a day, late data merged, too-late data set
  aside and counted.
- Streaming detection, scored against a ground truth the server cannot see.

## Quick start

```sh
docker compose up --build
```

Open <http://localhost:8405>. A simulated day takes eight minutes; the first alarms appear after about three. The town
runs in four containers (PostgreSQL, Mosquitto, server, simulator) whose memory limits add up to about 4.4 GB.
Buttons under the pipeline run the town fast and switch the gateways' credit window off. To see the pressure travel
back, run `docker compose pause postgres`, wait a minute, then `docker compose unpause postgres`.

## Architecture

![Architecture](docs/architecture.svg)

The path of one reading:

1. A gateway numbers the reading and publishes it at QoS 1, if it has credit; otherwise it waits in the gateway's
   bounded buffer.
2. A consumer checks it against its topic and the simulation clock (until the server has heard that clock it takes
   nothing, and the messages wait at the broker) and puts it on the queue of the writer that owns this
   meter. The MQTT receive maximum bounds all queues together.
3. A writer takes a batch, `COPY`s it into a temporary table, claims each `(device, seq)` in the identity table and
   stores what it claimed, together with the ledger counts and the numbers of the confirmed publications, in one
   transaction. Only then are the messages acknowledged.
4. When the watermark passes the end of a window it is closed, rolled up and examined.

## Decisions worth arguing about

**Acknowledge after commit, and give gateways credit.** Manual acknowledgement makes the server safe against crashes,
but it does not protect the broker: Mosquitto does not slow publishers down when a queue is full, it discards. So each
gateway numbers its publications and keeps at most 1,000 of them unconfirmed. The server stores which numbers it has
committed, in the same transaction as the readings, and publishes the count per gateway. A redelivery confirms nothing
twice, a server restart forgets no debt, and no amount of waiting gives credit back. Messages are written off only when
the broker no longer has a session of the server (checked on every connect, automatic reconnects included), or when an
operator says so (`POST /api/control` with `{"writeOff": true}`). A write-off starts a new numbering, so whatever turns
up later from before it pays for nothing. It also means that messages still at the broker after all then sit on top of
the new window: the bound is on what is outstanding since the last write-off. *Why not rely on the broker?* Measured
below. *Why not Kafka?* A log that keeps everything would
remove the drop, but meters speak MQTT, and the bridge would need the same care.

**Shed by rule, at the edge.** A full gateway buffer drops the oldest household reading first. If only feeder and inlet
readings are left, the oldest one that a newer reading of the same meter supersedes goes. What waits to be sent, again or
for the first time, never exceeds the buffer. Registers are cumulative, so a shed reading costs resolution, not energy.

**One identity per reading.** `(device, seq)` is claimed in a table of its own, which timely and late readings share:
the same reading under another timestamp is still a repeat. The `reading` table's key has to include the time, because
PostgreSQL requires the partition column in it, so it cannot do this job. A reading older than the retention period is
refused before anything is created for it, so an identity can be deleted once the row it guards is gone. A row the
database will never accept is set aside as rejected instead of holding up its batch.

**Rollups are recomputed, never added to.** A late reading marks its minute dirty; the closer recomputes that minute,
then the quarter hour, then the day from the level below. Running it twice changes nothing. A shared advisory lock in the
writers and an exclusive one for the instant the closer moves its barrier decide which side of a window a reading falls.

**Watermarks by hand.** The watermark is the slowest gateway's newest event time minus 30 simulated minutes. A gateway
silent for 20 s while others talk is left out, so one dead gateway does not stop the town. *Why not Kafka Streams or
Flink?* They do this well; the point here was to see each rule and test it.

**B-tree, not BRIN, on event time.** Readings arrive nearly in order, which suggests BRIN. But the one percent that are
hours late spread into every block range.

**Partitions are created beside the table, then attached.** `CREATE TABLE .. PARTITION OF` needs a lock that waits behind
any running report and then holds every writer behind it. The load test stalled on exactly this.

**Peers, not thresholds, in detection.** A meter is compared with its gateway's other meters, so a cold evening is not a
thousand anomalies. A district's feeder and inlet are compared with the sum of its meters for theft and leaks, and a
silent gateway raises one alarm instead of five hundred. *Why not a trained model?* There is nothing honest to train it
on but the simulator itself.

## Measured results

One laptop (20 threads, 32 GB, Docker Desktop with 16 GB), 23 December 2026. Other workloads ran on the machine
throughout, so read throughput and latency as ranges, not limits. Latency is from a gateway taking a reading into its
buffer to the commit. Sampling: once a second in the load runs (every two seconds in the recorded day) the server's
figures for the last full second are read, so a sample lags what it describes by up to a second. The rush is read as
samples 16 to 55 of its run, the recovery as everything after.

| What | Result |
|---|---|
| Normal running, 10,000 msg/s (240 samples of the recorded day) | p50 33 to 55 ms (median 37), p99 59 to 511 ms (median 67) |
| Rush: town run 11 times faster for 40 s, nominally 111,700 msg/s (speed times meters, not measured arrivals) | 32,000 to 127,000 msg/s committed from second to second (median 94,000), p99 up to 5.1 s |
| Recovery after the rush | p99 up to 4.1 s while the backlog drains |
| Rush run, audited | 4,252,464 published messages: 0 readings missing, 0 stored twice, 0 discarded; 527,727 readings shed |
| Database stalled 180 s, credit window on | at most 96,000 of 96,000 unconfirmed; 0 discarded, 0 missing, 0 stored twice; 1,418,212 readings shed |
| Database stalled 180 s, credit window off | up to 1,806,944 unconfirmed; broker discarded 1,265,039 messages; 1,258,859 readings missing |
| One recorded day (31 simulated hours) | 6,248,263 published messages: 0 missing, 0 stored twice; 31,237 repeats ignored, 1,666 too late and kept aside |

In the stall runs the longest p99 is 180 s: what arrives during a stall waits for its end. With the credit window the
price of a long stall is shedding at the gateways, counted reading by reading: a reading counts as shed only if no copy
of it got through.

**Detection**, on 20 simulated towns (seeds 12 to 31), each with its own registry. The rules were written while
looking at seeds 1 to 11 (the author's account; the repository cannot prove it). Readings are replayed in the order they reach the gateways, through the server's watermark, so
a reading that comes after its window was judged is not seen:

| Fault | Found | False alarms | Wrong type | Mean delay (simulated) |
|---|---|---|---|---|
| Stuck meter | 633 of 800 | 0 | 0 | 107 min |
| Impossible spikes | 553 of 600 | 6 | 0 | 100 min |
| Swapped wiring | 374 of 400 | 0 | 5 | 63 min |
| Dying battery | 600 of 600 | 0 | 0 | 4.9 h |
| Gateway down | 58 of 60 | 0 | 0 | 34 min |
| Theft (district) | 44 of 60 | 0 | 0 | 1.9 h |
| Water leak (district) | 43 of 60 | 5 | 2 | 7.3 h |

Precision 99.2 % (97.5 to 100 % between towns), recall 89.3 % (83.7 to 94.6 %). What is missed: meters frozen at zero
flow (they look like an empty flat), small thefts and small leaks. An alarm counts as correct when it is raised while a
fault of that type is active on that subject, or within two hours after it ended, whatever set it off. Further alarms
for a fault already found are repeats and count neither way. The recorded day uses the registry of seed 42 with
behaviour and faults from seed 7, which is one of the seeds the rules were written on; it has 122 of 129 faults found and 1 false alarm.

**Index on event time.** `docs/bench/index.sql` on one filled partition (1,205,870 readings, 79 MB), a 15 minute window,
second of two runs; the output is in `docs/bench/index.txt`:

| Index on `ts` | Size | Window query | Inserting the partition into an indexed table (two runs) |
|---|---|---|---|
| none | | 67 ms | not measured |
| BRIN, minmax | 32 kB | 57 ms | not measured |
| BRIN, minmax-multi | 88 kB | 50 ms | 0.64 and 0.68 s |
| B-tree | 26 MB | 14 ms | 1.9 and 1.9 s |

Late rows spread into every block range, so both BRIN scans still read about half the partition or more. The B-tree
answers the window several times faster and costs about three times as much to fill.

**What the load test found**, in the order it moved:

These are observations from the time of building; the samples behind them were not kept.

1. Ingest stopped for seconds at a time: creating a partition waited behind the rollup, and every writer behind it.
2. Then the writers' insert itself took as long: a join with the temporary table got a nested-loop plan.
3. Then writers waited on the rollup's transaction through a unique key on the dirty-minute log.
4. Sampling `pg_stat_activity` showed writers waiting for another writer's transaction, because
   a repeat had landed in a different batch than its original. With one queue per writer that wait no longer appeared.
5. An independent review then showed that the gateways gave themselves new credit after 20 s without a confirmation:
   an earlier recording of a 70 s stall, not kept here, had 476,417 messages unconfirmed against a claimed limit of 96,000.
   A test with a fast clock reproduces it, and the recordings are now checked against the limit, second by second.

Reproduce:

```sh
./mvnw test-compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/test-classes:target/classes:$(cat target/cp.txt)"     # ';' instead of ':' on Windows
java -cp "$CP" dev.karadurmus.metergrid.sim.DetectorBench 12 31
# the next ones need a fresh database and no simulator: docker compose down -v && docker compose up -d app
java -cp "$CP" dev.karadurmus.metergrid.sim.Recorder day web/src/recordings/day.json
java -cp "$CP" dev.karadurmus.metergrid.sim.Recorder overload on web/src/recordings/overload-on.json    # or: off
java -cp "$CP" dev.karadurmus.metergrid.sim.Recorder rush docs/bench/rush.json
docker compose exec -T postgres psql -U grid -d grid -v partition=reading_p82055 < docs/bench/index.sql
```

The partition name depends on the run; `\d+ reading` lists them.

## Tests

```sh
./mvnw verify                                   # Testcontainers: PostgreSQL 18 and Mosquitto
cd web && npm ci && npm test && npm run build:demo && npm run test:demo
```

The tests cover the loss audit itself (delete, skip or duplicate one reading and exactly that is reported) and the
scorer; a stall of ten minutes on the simulator's clock without fresh credit; a redelivery and a restart confirming
nothing twice; the wire cut between a commit and its acknowledgement, and a consumer session lost during an automatic
reconnect (one consumer, then another); late and refused news about written-off publications; the broker dropping when
credit is off; rejected publishers; the race between a closing window and a writer; alarms across a restart; partition
creation next to a long reader; retention.

## Limits

- One server instance. The watermark and the detector's state live in memory; after a restart the detector rebuilds its
  baselines from the stored readings before it judges again.
- The faults and the rules that find them were written by the same author. The scores say how well the rules separate
  what this simulator produces, not how they would do on a real grid.
- The thresholds were chosen for this town's size and reporting interval.
- The audit sees what happens from a gateway's buffer to the database. Readings lost on the radio side are counted by the
  simulator, not audited.
- **The credit bound holds per run of the simulator.** What a gateway has outstanding is not stored, so a restarted one
  begins with a full window beside whatever its predecessor left at the broker: each restart while the server is behind
  can add up to 1,000 messages per gateway, and two of them exceed the broker's queue limit.
- A restarted simulator replays the town to get its registers back; what sat in gateway buffers at that moment is lost,
  and the replay takes longer the longer the town has run.
- After a lost broker session the server writes off everything outstanding, also what other consumers' sessions still
  hold, so for that moment the broker can hold up to two windows.
- Identities and too-late readings are deleted row by row at each retention step. The recorded runs are shorter than
  the retention period of three simulated days, so what that costs was not measured.
- A restarted server takes nothing until a simulator has told the time, and never takes the time to be earlier than
  what it has already closed; with a persistent broker it hears the last one
  at once.
- A message the broker discards is never confirmed, so with the credit window on, anything that makes the broker drop
  (a queue limit below the sum of all credit, for one) slows the gateway down until it is written off. A larger town
  needs the queue limit and the credit changed together.
- No authentication or TLS: every port listens on the loopback interface only. Anything on this machine can publish. The
  server rejects readings whose gateway does not match the topic and the meter, or whose time runs ahead of the
  simulation clock, but it cannot tell a forged clock from the simulator's, or a forged publication number on an otherwise valid reading
  from a real one.

## Licence

MIT

## Türkçe özet

Sayaç Ağı, elli bin benzetilmiş akıllı sayacın okumalarını MQTT üzerinden alıp bölümlenmiş PostgreSQL'e yazar. Onay
ancak kayıt kalıcı olduktan sonra verilir, tekrarlar etki yaratmaz. Ağ geçidinin kredisi zamanla yenilenmez: ya bu onayla ya da mesajların kaybolduğu kesinleşince (aracı oturumu yitirince veya operatör bildirince) geri gelir. Yük artınca ağ geçitleri bekler ve neyi attıklarını
sayar. Olay zamanı pencereleriyle takılı kalan, oynanmış ve sızdıran noktalar bulunur; isabet oranı, sunucunun
göremediği gerçek arıza listesiyle ölçülür.
