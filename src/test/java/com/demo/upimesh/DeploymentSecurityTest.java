package com.demo.upimesh;

import org.junit.jupiter.api.Test;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("deployment")
class DeploymentSecurityTest {

    @Autowired private TestRestTemplate rest;
    @Autowired private ServletWebServerApplicationContext webServerContext;

    @Test
    void deploymentTomcatUsesConfiguredRequestReadIdleTimeout() {
        TomcatWebServer webServer = (TomcatWebServer) webServerContext.getWebServer();
        AbstractHttp11Protocol<?> protocol = (AbstractHttp11Protocol<?>) webServer
                .getTomcat().getConnector().getProtocolHandler();

        assertEquals(20_000, protocol.getConnectionTimeout());
        assertTrue(protocol.getDisableUploadTimeout(),
                "Tomcat should apply connectionTimeout while reading request bodies");
    }

    @Test
    void maintenanceEndpointsAreAbsentAndDashboardDoesNotShowReset() {
        assertEquals(404, rest.postForEntity("/api/mesh/reset", null, String.class).getStatusCode().value());
        assertEquals(404, rest.postForEntity("/api/bridge/ingest", null, String.class).getStatusCode().value());
        String page = rest.getForObject("/", String.class);
        assertNotNull(page);
        assertFalse(page.contains("resetControl"));
        assertTrue(page.contains("No real money moves"));
        assertTrue(page.contains("not real payment authorization"));
        assertTrue(page.contains("shared between visitors"));
    }

    @Test
    void invalidDemoRequestsReturn400AndPollingRemainsAvailable() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        HttpEntity<String> invalid = new HttpEntity<>("""
                {"senderVpa":"attacker@demo","receiverVpa":"bob@demo","amount":5,"pin":"1234","ttl":5,"startDevice":"phone-alice"}
                """, headers);
        assertEquals(400, rest.postForEntity("/api/demo/send", invalid, String.class).getStatusCode().value());

        HttpEntity<String> badTtl = new HttpEntity<>("""
                {"senderVpa":"alice@demo","receiverVpa":"bob@demo","amount":5,"pin":"1234","ttl":6,"startDevice":"phone-alice"}
                """, headers);
        assertEquals(400, rest.postForEntity("/api/demo/send", badTtl, String.class).getStatusCode().value());
        assertEquals(200, rest.getForEntity("/api/mesh/state", String.class).getStatusCode().value());
        assertEquals(200, rest.getForEntity("/api/accounts", String.class).getStatusCode().value());
    }

    @Test
    void normalDashboardMutationFlowStillWorks() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        HttpEntity<String> valid = new HttpEntity<>("""
                {"senderVpa":"alice@demo","receiverVpa":"bob@demo","amount":5.00,"pin":"1234","ttl":5,"startDevice":"phone-alice"}
                """, headers);
        assertEquals(200, rest.postForEntity("/api/demo/send", valid, String.class).getStatusCode().value());
        assertEquals(200, rest.postForEntity("/api/mesh/gossip", null, String.class).getStatusCode().value());
        assertEquals(200, rest.postForEntity("/api/mesh/flush", null, String.class).getStatusCode().value());
        assertEquals(200, rest.getForEntity("/api/transactions", String.class).getStatusCode().value());
    }
}
