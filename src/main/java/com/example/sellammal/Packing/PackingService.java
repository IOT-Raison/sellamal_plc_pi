package com.example.sellammal.Packing;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import com.example.sellammal.Config.PLCConfig;
import com.example.sellammal.Modbus.PlcConnectionManager;

/**
 * Packing machine (on the Huller PLC).
 *
 * Each of the 5 recipes has its own set weight and its OWN running totalizer and bag counter
 * in the PLC; the registers show the counters of the recipe whose set weight is active. The
 * counters never reset per batch, so the cloud works out batch totals from DIFFERENCES between
 * readings. This service therefore sends READINGS (not individual bags):
 *   - immediately when the set weight changes (start of a new batch: the starting point),
 *   - immediately for the first bag after that (exact batch start time),
 *   - then at most once per packing.send-interval-ms (default 1 min) while counters change,
 *     with the latest counters and the time of the last bag change (exact batch end time).
 * Readings are buffered in data/packing-buffer.jsonl and POSTed to packing.api.url.
 */
@Service
public class PackingService {

    private static final Logger log = LoggerFactory.getLogger(PackingService.class);
    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_PER_RUN = 500;

    private final PlcConnectionManager plcConnections;
    private final BatchTracker batches;
    private final PackingBuffer buffer;
    private final RestTemplate rest;
    private final Path stateFile = Paths.get("data", "packing-sent.properties").toAbsolutePath();

    @Value("${packing.enabled:true}") private boolean enabled;
    @Value("${packing.api.url:}") private String apiUrl;
    @Value("${packing.api.key:}") private String apiKey;
    @Value("${packing.device-id:23}") private int deviceId;
    @Value("${packing.zone:Asia/Kolkata}") private String zone;
    @Value("${packing.plc-ip:192.168.1.1}") private String plcIp;
    @Value("${packing.plc-port:502}") private int plcPort;
    @Value("${packing.set-weight-address:41390}") private int setWeightAddr;
    @Value("${packing.totalizer-address:41398}") private int totalizerAddr;
    @Value("${packing.bag-count-address:41400}") private int bagCountAddr;
    @Value("${packing.set-weight-type:FLOAT32}") private String setWeightType;
    @Value("${packing.totalizer-type:FLOAT32}") private String totalizerType;
    @Value("${packing.bag-count-type:INT32}") private String bagCountType;
    /** While counters change, send a reading at most this often (ms). */
    @Value("${packing.send-interval-ms:60000}") private long sendIntervalMs;
    @Value("${modbus.address-base:40001}") private int addressBase;
    @Value("${modbus.word-order:ABCD}") private String wordOrder;
    @Value("${modbus.unit-id:1}") private int unitId;

    // What was last SENT (persisted, so a restart continues the same batch correctly)
    private String sentBatchId;
    private Long sentBagCount;
    private Double sentTotalizer;
    private long sentAtMs;
    private boolean stateLoaded;

    // Latest values SEEN for the current batch, not yet sent
    private Long seenBagCount;
    private Double seenTotalizer;
    private Double seenSetWeight;
    private String seenAt;           // time of the last bag count change
    private boolean pending;
    private boolean firstBagSent;    // first bag after the batch start already sent?

    private int consecutiveFailures;
    private volatile boolean blockReadRefused;

    public PackingService(PlcConnectionManager plcConnections, BatchTracker batches, PackingBuffer buffer) {
        this.plcConnections = plcConnections;
        this.batches = batches;
        this.buffer = buffer;
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(10_000);
        f.setReadTimeout(30_000);
        this.rest = new RestTemplate(f);
    }

    /** One consistent snapshot of the three values. */
    public record Snapshot(double setWeight, double totalizer, long bagCount) {
    }

    public Snapshot readSnapshot() throws Exception {
        PLCConfig plc = new PLCConfig("Huller PLC", plcIp, plcPort);
        int start = Math.min(setWeightAddr, Math.min(totalizerAddr, bagCountAddr));
        int end = Math.max(setWeightAddr, Math.max(totalizerAddr, bagCountAddr)) + 2;
        synchronized (plcConnections.lockFor(plc)) {
            if (end - start <= 60 && !blockReadRefused) {
                // All three in ONE Modbus request, so totalizer and bag count are from the same moment
                try {
                    int[] regs = plcConnections.readHoldingRegisters(plc, unitId, start - addressBase, end - start);
                    return new Snapshot(
                            round3(decode(regs, setWeightAddr - start, setWeightType, setWeightAddr)),
                            round3(decode(regs, totalizerAddr - start, totalizerType, totalizerAddr)),
                            Math.round(decode(regs, bagCountAddr - start, bagCountType, bagCountAddr)));
                } catch (com.ghgande.j2mod.modbus.ModbusSlaveException ex) {
                    blockReadRefused = true;
                    log.warn("PLC refused block read {}-{} ({}); reading packing values individually",
                            start, end - 1, ex.getMessage());
                }
            }
            return new Snapshot(
                    round3(readOne(plc, setWeightAddr, setWeightType)),
                    round3(readOne(plc, totalizerAddr, totalizerType)),
                    Math.round(readOne(plc, bagCountAddr, bagCountType)));
        }
    }

    @Scheduled(fixedDelayString = "${packing.poll-ms:1000}")
    public synchronized void poll() {
        if (!enabled) {
            return;
        }
        Snapshot s;
        try {
            s = readSnapshot();
            if (consecutiveFailures > 0) {
                log.info("Packing machine reachable again after {} failed polls", consecutiveFailures);
            }
            consecutiveFailures = 0;
        } catch (Exception ex) {
            if (consecutiveFailures++ % 60 == 0) {
                log.error("Failed to read packing machine from {} ({} failures): {}",
                        plcIp, consecutiveFailures, ex.getMessage());
            }
            return;
        }

        ZonedDateTime now = ZonedDateTime.now(ZoneId.of(zone));
        String nowText = now.format(DT);
        long nowMs = System.currentTimeMillis();
        String batchId = batches.batchFor(s.setWeight(), now);
        loadState();

        if (!batchId.equals(sentBatchId)) {
            // Set weight changed (or very first run): close the old batch with its last values,
            // then send the starting point of the new batch.
            if (pending && sentBatchId != null) {
                send(seenAt, sentBatchId, seenSetWeight, seenTotalizer, seenBagCount, nowMs);
            }
            log.info("Batch {} started: set weight {} kg, starting bag count {}, totalizer {}",
                    batchId, s.setWeight(), s.bagCount(), s.totalizer());
            send(nowText, batchId, s.setWeight(), s.totalizer(), s.bagCount(), nowMs);
            seenBagCount = s.bagCount();
            seenTotalizer = s.totalizer();
            seenSetWeight = s.setWeight();
            seenAt = nowText;
            pending = false;
            firstBagSent = false;
            return;
        }

        if (seenBagCount == null) {               // after a restart within the same batch
            seenBagCount = sentBagCount;
            seenTotalizer = sentTotalizer;
            seenSetWeight = s.setWeight();
            firstBagSent = true;
        }
        if (s.bagCount() != seenBagCount) {
            seenAt = nowText;                     // time of the latest bag change
            pending = true;
        }
        if (s.totalizer() != seenTotalizer) {
            pending = true;                       // weight may update just after the count
        }
        seenBagCount = s.bagCount();
        seenTotalizer = s.totalizer();
        seenSetWeight = s.setWeight();

        if (pending && (!firstBagSent || nowMs - sentAtMs >= sendIntervalMs)) {
            send(seenAt, batchId, seenSetWeight, seenTotalizer, seenBagCount, nowMs);
            pending = false;
            firstBagSent = true;
        }
    }

    private void send(String time, String batchId, double setWeight, double totalizer, long bagCount, long nowMs) {
        PackingRecord r = new PackingRecord(time, deviceId, batchId, setWeight, totalizer, bagCount);
        saveState(batchId, bagCount, totalizer, nowMs);
        if (apiUrl == null || apiUrl.isBlank()) {
            log.info("Packing reading (not uploaded, packing.api.url empty): {}", r);
            return;
        }
        try {
            buffer.append(r);
            log.info("Packing reading batch={} setWeight={} bagCount={} totalizer={} at {}",
                    batchId, setWeight, bagCount, totalizer, time);
        } catch (Exception ex) {
            log.error("Could not buffer packing reading: {}", ex.getMessage());
        }
    }

    /** Live values for /api/packing/test (nothing is sent). */
    public synchronized Object live() throws Exception {
        Snapshot s = readSnapshot();
        loadState();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("setWeight", s.setWeight());
        m.put("totalizer", s.totalizer());
        m.put("bagCount", s.bagCount());
        m.put("currentBatch", batches.currentBatchId());
        m.put("lastSentBatch", sentBatchId);
        m.put("lastSentBagCount", sentBagCount);
        m.put("lastSentTotalizer", sentTotalizer);
        m.put("unsentChanges", pending);
        return m;
    }

    @Scheduled(fixedDelay = 5000)
    public void upload() {
        if (!enabled || apiUrl == null || apiUrl.isBlank()) {
            return;
        }
        for (int i = 0; i < MAX_PER_RUN; i++) {
            try {
                PackingRecord r = buffer.peek();
                if (r == null) {
                    return;
                }
                HttpHeaders h = new HttpHeaders();
                h.setContentType(MediaType.APPLICATION_JSON);
                if (apiKey != null && !apiKey.isBlank()) {
                    h.set("X-API-Key", apiKey);
                }
                ResponseEntity<String> resp = rest.postForEntity(apiUrl, new HttpEntity<>(r, h), String.class);
                if (!resp.getStatusCode().is2xxSuccessful()) {
                    log.error("Packing upload rejected HTTP {}; record retained", resp.getStatusCode());
                    return;
                }
                buffer.removeFirst();
                log.info("Uploaded packing reading batch={} bagCount={} at {}", r.batchId(), r.bagCount(), r.dateTime());
            } catch (HttpClientErrorException ex) {
                log.error("Packing record rejected permanently (HTTP {}), dropping it: {}",
                        ex.getStatusCode(), ex.getResponseBodyAsString());
                try {
                    buffer.removeFirst();
                } catch (Exception e) {
                    return;
                }
            } catch (Exception ex) {
                log.error("Packing upload failed; record retained: {}", ex.getMessage());
                return;
            }
        }
    }

    // ---------- state ----------

    private void loadState() {
        if (stateLoaded) {
            return;
        }
        stateLoaded = true;
        try {
            if (Files.exists(stateFile)) {
                Properties p = new Properties();
                try (var r = Files.newBufferedReader(stateFile, StandardCharsets.UTF_8)) {
                    p.load(r);
                }
                sentBatchId = p.getProperty("batchId");
                sentBagCount = Long.valueOf(p.getProperty("bagCount"));
                sentTotalizer = Double.valueOf(p.getProperty("totalizer"));
                sentAtMs = Long.parseLong(p.getProperty("sentAtMs", "0"));
                log.info("Resumed packing batch {} at bag count {}, totalizer {}", sentBatchId, sentBagCount, sentTotalizer);
            }
        } catch (Exception ex) {
            log.error("Could not read {}: {}", stateFile, ex.getMessage());
        }
    }

    private void saveState(String batchId, long bagCount, double totalizer, long nowMs) {
        sentBatchId = batchId;
        sentBagCount = bagCount;
        sentTotalizer = totalizer;
        sentAtMs = nowMs;
        try {
            Files.createDirectories(stateFile.getParent());
            Properties p = new Properties();
            p.setProperty("batchId", batchId);
            p.setProperty("bagCount", Long.toString(bagCount));
            p.setProperty("totalizer", Double.toString(totalizer));
            p.setProperty("sentAtMs", Long.toString(nowMs));
            Path tmp = stateFile.resolveSibling("packing-sent.properties.tmp");
            try (var w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                p.store(w, "Last packing reading sent");
            }
            Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception ex) {
            log.error("Could not save {}: {}", stateFile, ex.getMessage());
        }
    }

    // ---------- helpers ----------

    private double readOne(PLCConfig plc, int address, String type) throws Exception {
        int n = isOneRegister(type) ? 1 : 2;
        int[] regs = plcConnections.readHoldingRegisters(plc, unitId, address - addressBase, n);
        return decode(regs, 0, type, address);
    }

    private static boolean isOneRegister(String type) {
        String t = type.toUpperCase(Locale.ROOT);
        return t.equals("INT16") || t.equals("UINT16");
    }

    private double decode(int[] regs, int i, String type, int address) {
        String t = type.toUpperCase(Locale.ROOT);
        if (t.equals("INT16")) return (short) regs[i];
        if (t.equals("UINT16")) return regs[i];
        boolean swap = "CDAB".equalsIgnoreCase(wordOrder);
        int hi = swap ? regs[i + 1] : regs[i];
        int lo = swap ? regs[i] : regs[i + 1];
        int raw = (hi << 16) | (lo & 0xFFFF);
        switch (t) {
            case "INT32":  return raw;
            case "UINT32": return raw & 0xFFFFFFFFL;
            default:
                float f = Float.intBitsToFloat(raw);
                if (Float.isNaN(f) || Float.isInfinite(f)) {
                    throw new IllegalStateException("NaN/Inf at " + address + " - check type/word order");
                }
                return f;
        }
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
