package dev.karadurmus.metergrid.api;

import dev.karadurmus.metergrid.reading.SimCounters;

/**
 * The pipeline at one instant.
 *
 * @param messagesPerSecond committed during the last second
 * @param inBroker          sent by the gateways and not confirmed: what they have outstanding
 * @param ledger            as committed with the readings, at most a second or so old
 * @param p50Millis         from the gateway receiving a reading to its commit, over the last second
 * @param watermarkMillis   event time up to which windows are closed
 * @param sim               the gateways' own counters; {@code null} without a simulator
 */
public record PipelineStats(long at, long messagesPerSecond, long inBroker, long brokerDropped, long p50Millis,
        long p99Millis, long watermarkMillis, long failedBatches, LedgerStore.Ledger ledger, SimCounters sim) {
}
