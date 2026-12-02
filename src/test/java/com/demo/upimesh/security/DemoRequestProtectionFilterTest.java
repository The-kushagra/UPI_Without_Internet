package com.demo.upimesh.security;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class DemoRequestProtectionFilterTest {

    @Test
    void capsApiBodiesAtSixteenKilobytes() throws Exception {
        DemoRequestProtectionFilter filter = new DemoRequestProtectionFilter();
        MockHttpServletRequest request = request("POST", "/api/demo/send");
        request.setContent(new byte[DemoRequestProtectionFilter.MAX_REQUEST_BODY_BYTES + 1]);
        request.addHeader("Content-Type", "application/json");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> fail("oversized request reached endpoint"));

        assertEquals(413, response.getStatus());
    }

    @Test
    void permitsAndReplaysBodyAtSixteenKilobyteBoundary() throws Exception {
        DemoRequestProtectionFilter filter = new DemoRequestProtectionFilter();
        byte[] body = new byte[DemoRequestProtectionFilter.MAX_REQUEST_BODY_BYTES];
        MockHttpServletRequest request = request("POST", "/api/demo/send");
        request.setContent(body);
        request.addHeader("Content-Type", "application/json");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (wrapped, ignored) -> {
            try {
                assertArrayEquals(body, wrapped.getInputStream().readAllBytes());
                ((MockHttpServletResponse) ignored).setStatus(200);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });

        assertEquals(200, response.getStatus());
    }

    @Test
    void permitsThirtyMutationsThenReturns429AndDoesNotLimitPollingGets() throws Exception {
        AtomicLong now = new AtomicLong();
        DemoRequestProtectionFilter filter = new DemoRequestProtectionFilter(now::get);
        for (int i = 0; i < 30; i++) {
            MockHttpServletResponse response = invoke(filter, request("POST", "/api/mesh/gossip"));
            assertEquals(200, response.getStatus());
        }
        assertEquals(429, invoke(filter, request("POST", "/api/mesh/gossip")).getStatus());
        assertEquals(200, invoke(filter, request("GET", "/api/mesh/state")).getStatus());
        assertEquals(200, invoke(filter, request("POST", "/api/mesh/reset")).getStatus());
        now.set(TimeUnit.MINUTES.toNanos(1) + 1);
        assertEquals(200, invoke(filter, request("POST", "/api/mesh/gossip")).getStatus());
    }

    @Test
    void rejectsSixthConcurrentMutationWith503AndReleasesSlots() throws Exception {
        DemoRequestProtectionFilter filter = new DemoRequestProtectionFilter();
        CountDownLatch entered = new CountDownLatch(5);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread[] workers = new Thread[5];
        for (int i = 0; i < workers.length; i++) {
            workers[i] = new Thread(() -> {
                try {
                    filter.doFilter(request("POST", "/api/demo/send"), new MockHttpServletResponse(),
                            (req, res) -> {
                                entered.countDown();
                                try {
                                    if (!release.await(3, TimeUnit.SECONDS)) throw new IOException("test timed out");
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new IOException(e);
                                }
                            });
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            });
            workers[i].start();
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        assertEquals(503, invoke(filter, request("POST", "/api/mesh/flush")).getStatus());
        release.countDown();
        for (Thread worker : workers) worker.join(3000);
        assertNull(failure.get());
        assertEquals(200, invoke(filter, request("POST", "/api/mesh/flush")).getStatus());
    }

    private static MockHttpServletResponse invoke(DemoRequestProtectionFilter filter,
                                                   MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> ((MockHttpServletResponse) res).setStatus(200));
        return response;
    }

    private static MockHttpServletRequest request(String method, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setRequestURI(path);
        return request;
    }
}
