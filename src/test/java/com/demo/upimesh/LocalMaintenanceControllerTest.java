package com.demo.upimesh;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.assertEquals;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("local")
class LocalMaintenanceControllerTest {

    @Autowired private TestRestTemplate rest;

    @Test
    void resetAndBridgeRoutesRemainAvailableLocallyAndValidateNodeId() {
        assertEquals(200, rest.postForEntity("/api/mesh/reset", null, String.class).getStatusCode().value());

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Bridge-Node-Id", "<script>");
        headers.set("X-Hop-Count", "0");
        HttpEntity<String> packet = new HttpEntity<>("""
                {"packetId":"packet-1","ttl":5,"createdAt":1760000000000,"ciphertext":"ciphertext"}
                """, headers);
        assertEquals(400, rest.postForEntity("/api/bridge/ingest", packet, String.class).getStatusCode().value());

        headers.set("X-Bridge-Node-Id", "bridge-local");
        headers.set("X-Hop-Count", "6");
        assertEquals(400, rest.postForEntity("/api/bridge/ingest", packet, String.class).getStatusCode().value());

        headers.set("X-Hop-Count", "0");
        HttpEntity<String> invalidTtl = new HttpEntity<>("""
                {"packetId":"packet-1","ttl":6,"createdAt":1760000000000,"ciphertext":"ciphertext"}
                """, headers);
        assertEquals(400, rest.postForEntity("/api/bridge/ingest", invalidTtl, String.class).getStatusCode().value());
    }
}
