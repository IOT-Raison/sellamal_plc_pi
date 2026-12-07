package com.example.sellammal.Packing;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;

/**
 * One packing reading, as sent to the packing API:
 * {"dateTime":"2026-12-07 13:20:05","deviceId":23,"batchId":"26120713185.03",
 *  "setWeight":5.03,"totalizer":111864.375,"bagCount":22359}
 *
 * totalizer and bagCount are the PLC's running counters of the recipe with this set weight
 * (full values, never reset per batch). The cloud computes batch totals from differences.
 * dateTime = time of the latest bag count change (or of the set-weight change for a batch start).
 */
@JsonPropertyOrder({"dateTime", "deviceId", "batchId", "setWeight", "totalizer", "bagCount"})
public record PackingRecord(
        String dateTime,
        int deviceId,
        String batchId,
        double setWeight,
        double totalizer,
        long bagCount) {
}
