package com.demo.upimesh;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import java.net.URI;
import java.net.Socket;
import java.net.HttpURLConnection;
import java.net.URL;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "upi.test.uri-protection-context=isolated")
@ActiveProfiles("deployment")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DeploymentUriProtectionTest {

    @Autowired private TestRestTemplate rest;
    @LocalServerPort private int port;

    @Test
    void rejectsPathAliasesAndContinuesToLimitCanonicalMutations() throws Exception {
        assertEquals(200, rest.getForEntity("/", String.class).getStatusCode().value());
        assertEquals(200, rest.getForEntity("/api/mesh/state", String.class).getStatusCode().value());

        String validSend = """
                {"senderVpa":"alice@demo","receiverVpa":"bob@demo","amount":5,"pin":"1234","ttl":5,"startDevice":"phone-alice"}
                """;
        assertRejectedPath("/api%2Fdemo/send", validSend);
        assertRejectedPath("/api/demo%2Fsend", validSend);
        assertRejectedPath("/%61pi/demo/send", validSend);
        assertRejectedPath("/api/demo/send;probe=1", validSend);

        String oversizedBody = "x".repeat(16 * 1024 + 1);
        ResponseEntity<String> oversized = post("/%61pi/demo/send", oversizedBody);
        assertEquals(400, oversized.getStatusCode().value(),
                "encoded API prefixes must be rejected before body-limit classification");

        ResponseEntity<String> normalOversized = post("/api/demo/send", oversizedBody);
        assertEquals(413, normalOversized.getStatusCode().value());

        assertEquals(200, postJson(validSend).getStatusCode().value());

        String chunkedOversizedJson = "{\"senderVpa\":\"alice@demo\",\"receiverVpa\":\"bob@demo\","
                + "\"amount\":5,\"pin\":\"1234\",\"padding\":\""
                + "x".repeat(17 * 1024) + "\"}";
        assertEquals(413, postChunked("/api/demo/send", chunkedOversizedJson));

        // Unknown and profile-disabled routes must return without waiting for or
        // consuming an incomplete chunked body, even when its announced chunk is large.
        assertEquals(404, postIncompleteChunked("/api/not-a-route"));
        assertEquals(404, postIncompleteChunked("/api/bridge/ingest"));

        // Failed body conversions must release permits before the concurrency check.
        for (int i = 0; i < 5; i++) {
            assertEquals(400, postJson("{").getStatusCode().value());
        }
        assertFiveConcurrentBodiesAreAdmittedAndSixthGets503(validSend);

        // The valid send, oversized chunked send, five invalid sends, and five
        // concurrent sends consumed 12 requests; 18 more reach the 30-request cap.
        for (int i = 0; i < 18; i++) {
            assertEquals(200, rest.postForEntity("/api/mesh/gossip", null, String.class)
                    .getStatusCode().value());
        }
        ResponseEntity<String> limited = rest.postForEntity(
                "/api/mesh/gossip", null, String.class);
        assertEquals(429, limited.getStatusCode().value());
        assertEquals("60", limited.getHeaders().getFirst("Retry-After"));
        assertTrue(limited.getHeaders().getContentType().isCompatibleWith(MediaType.APPLICATION_JSON));
    }

    private void assertRejectedPath(String path, String body) {
        assertEquals(400, post(path, body).getStatusCode().value(), path);
    }

    private ResponseEntity<String> post(String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange(URI.create("http://localhost:" + port + path), HttpMethod.POST,
                new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> postJson(String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.postForEntity("/api/demo/send", new HttpEntity<>(body, headers), String.class);
    }

    private int postChunked(String path, String body) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "http://localhost:" + port + path).openConnection();
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setChunkedStreamingMode(1024);
        connection.setRequestProperty("Content-Type", "application/json");
        try (OutputStream output = connection.getOutputStream()) {
            output.write(body.getBytes(StandardCharsets.UTF_8));
        }
        int status = connection.getResponseCode();
        try (var response = status >= 400 ? connection.getErrorStream() : connection.getInputStream()) {
            if (response != null) response.readAllBytes();
        }
        connection.disconnect();
        return status;
    }

    private int postIncompleteChunked(String path) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(3_000);
            OutputStream output = socket.getOutputStream();
            String headers = "POST " + path + " HTTP/1.1\r\n"
                    + "Host: localhost\r\n"
                    + "Transfer-Encoding: chunked\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Connection: close\r\n\r\n"
                    + "4001\r\n{";
            output.write(headers.getBytes(StandardCharsets.US_ASCII));
            output.flush();

            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            String statusLine = reader.readLine();
            assertTrue(statusLine != null, "server returned no HTTP response");
            return Integer.parseInt(statusLine.split(" ")[1]);
        }
    }

    private void assertFiveConcurrentBodiesAreAdmittedAndSixthGets503(String validSend) throws Exception {
        byte[] fullBody = validSend.getBytes(StandardCharsets.UTF_8);
        int contentLength = fullBody.length + 20;
        byte[] paddedBody = (validSend + " ".repeat(20)).getBytes(StandardCharsets.UTF_8);
        assertEquals(contentLength, paddedBody.length);

        List<Socket> sockets = new ArrayList<>();
        List<BufferedReader> readers = new ArrayList<>();
        try {
            for (int i = 0; i < 5; i++) {
                Socket socket = new Socket("127.0.0.1", port);
                socket.setSoTimeout(5_000);
                sockets.add(socket);
                OutputStream output = socket.getOutputStream();
                String headers = "POST /api/demo/send HTTP/1.1\r\n"
                        + "Host: localhost\r\n"
                        + "Content-Type: application/json\r\n"
                        + "Content-Length: " + contentLength + "\r\n"
                        + "Connection: close\r\n\r\n";
                output.write(headers.getBytes(StandardCharsets.US_ASCII));
                output.write(paddedBody, 0, 1);
                output.flush();
                readers.add(new BufferedReader(new InputStreamReader(
                        socket.getInputStream(), StandardCharsets.US_ASCII)));
            }

            Thread.sleep(250);
            assertEquals(503, rest.postForEntity("/api/mesh/gossip", null, String.class)
                    .getStatusCode().value());

            for (int i = 0; i < sockets.size(); i++) {
                OutputStream output = sockets.get(i).getOutputStream();
                output.write(paddedBody, 1, paddedBody.length - 1);
                output.flush();
            }
            for (BufferedReader reader : readers) {
                String statusLine = reader.readLine();
                assertTrue(statusLine != null && statusLine.contains(" 200 "),
                        "every held mutation should complete after its body arrives: " + statusLine);
            }
        } finally {
            for (Socket socket : sockets) {
                try { socket.close(); } catch (Exception ignored) { }
            }
        }
    }
}
