package com.example.sellammal.DTO;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Energy-meter record sent to the cloud:
 * {"deviceId":11,"recorded_at":"2026-12-11 16:31:00","data":{...}}
 *
 * recorded_at = time the meter was read on the Pi (plant time, yyyy-MM-dd HH:mm:ss), so readings
 * that wait in the buffer during an outage still carry the time they were taken. Kept as text
 * so the buffer file (Jackson 2) and the upload (Jackson 3) both write it the same way.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@JsonPropertyOrder({"deviceId", "recorded_at", "data"})
public class CloudPayload {
    private int deviceId;
    private String recorded_at;
    private MeterData data;
}
