package dev.karadurmus.metergrid.ingest;

import java.util.List;

/**
 * What one committed transaction did with its deliveries. {@code stored + duplicate + tooLate + rejected} equals
 * {@code deliveries}; {@code lateMerged} counts those of {@code stored} that arrived after their window had closed.
 *
 * @param effective the deliveries as they were treated: what the transaction itself refused is refused here too
 */
public record BatchResult(int deliveries, int stored, int duplicate, int lateMerged, int tooLate, int rejected,
        List<Delivery> effective) {
}
