package com.demo.upimesh.controller;

import com.demo.upimesh.model.MeshPacket;
import com.demo.upimesh.service.BridgeIngestionService;
import com.demo.upimesh.service.IdempotencyService;
import com.demo.upimesh.service.MeshSimulatorService;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.regex.Pattern;

/** Local-only maintenance and bridge routes; neither is exposed by deployment profile. */
@RestController
@RequestMapping("/api")
@Profile("!deployment")
public class LocalDemoMaintenanceController {

    private static final Pattern BRIDGE_NODE_ID =
            Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    private static final int MAX_HOP_COUNT = 5;

    private final MeshSimulatorService mesh;
    private final IdempotencyService idempotency;
    private final BridgeIngestionService bridge;

    public LocalDemoMaintenanceController(MeshSimulatorService mesh,
                                          IdempotencyService idempotency,
                                          BridgeIngestionService bridge) {
        this.mesh = mesh;
        this.idempotency = idempotency;
        this.bridge = bridge;
    }

    @PostMapping("/mesh/reset")
    public Map<String, Object> meshReset() {
        mesh.resetMesh();
        idempotency.clear();
        return Map.of("status", "mesh and idempotency cache cleared");
    }

    @PostMapping("/bridge/ingest")
    public ResponseEntity<?> ingest(
            @Valid @RequestBody MeshPacket packet,
            @RequestHeader(value = "X-Bridge-Node-Id", defaultValue = "unknown") String bridgeNodeId,
            @RequestHeader(value = "X-Hop-Count", defaultValue = "0") int hopCount) {

        if (!BRIDGE_NODE_ID.matcher(bridgeNodeId).matches()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Invalid bridge node ID."));
        }
        if (hopCount < 0 || hopCount > MAX_HOP_COUNT) {
            return ResponseEntity.badRequest().body(Map.of("error", "Hop count must be between 0 and 5."));
        }

        return ResponseEntity.ok(bridge.ingest(packet, bridgeNodeId, hopCount));
    }
}
