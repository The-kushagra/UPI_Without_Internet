package com.demo.upimesh.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.server.PathContainer;
import org.springframework.http.server.RequestPath;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Set;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Request bounds for the anonymous, shared browser demo. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class DemoRequestProtectionFilter extends OncePerRequestFilter {

    public static final int MAX_REQUEST_BODY_BYTES = 16 * 1024;
    public static final int MAX_MUTATIONS_PER_MINUTE = 30;
    public static final int MAX_CONCURRENT_MUTATIONS = 5;

    private static final long RATE_WINDOW_NANOS = TimeUnit.MINUTES.toNanos(1);
    private static final Set<String> LIMITED_POST_PATHS = Set.of(
            "/api/demo/send",
            "/api/mesh/gossip",
            "/api/mesh/flush"
    );

    private final LongSupplier ticker;
    private final Object rateLock = new Object();
    private final Deque<Long> recentMutations = new ArrayDeque<>();
    private final Semaphore mutationSlots = new Semaphore(MAX_CONCURRENT_MUTATIONS);

    public DemoRequestProtectionFilter() {
        this(System::nanoTime);
    }

    DemoRequestProtectionFilter(LongSupplier ticker) {
        this.ticker = ticker;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String requestUri = request.getRequestURI();
        String path = canonicalPath(request);
        boolean limitedMutation = "POST".equalsIgnoreCase(request.getMethod())
                && LIMITED_POST_PATHS.contains(path);
        boolean bodyMethod = isBodyMethod(request.getMethod());
        boolean apiBodyRequest = path.startsWith("/api/") && bodyMethod;
        boolean apiPathCandidate = (path.startsWith("/api") || requestUri.startsWith("/api"))
                && bodyMethod;

        if (containsAmbiguousPathSyntax(requestUri)
                && (limitedMutation || apiBodyRequest || apiPathCandidate)) {
            writeJsonError(response, HttpServletResponse.SC_BAD_REQUEST,
                    "Encoded and matrix-parameter request paths are not supported.", null);
            return;
        }

        if (apiBodyRequest && request.getContentLengthLong() > MAX_REQUEST_BODY_BYTES) {
            writeJsonError(response, 413, "Request body exceeds 16 KB.", null);
            return;
        }

        if (limitedMutation && !mutationSlots.tryAcquire()) {
            writeJsonError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "Too many demo actions are running. Try again shortly.", "1");
            return;
        }

        try {
            if (limitedMutation && !allowMutation()) {
                writeJsonError(response, 429,
                        "Demo request limit reached. Try again in a minute.", "60");
                return;
            }

            HttpServletRequest boundedRequest = apiBodyRequest
                    && (request.getContentLengthLong() != 0
                    || request.getHeader("Transfer-Encoding") != null)
                    ? new LimitedBodyRequest(request, response)
                    : request;
            chain.doFilter(boundedRequest, response);
        } finally {
            if (limitedMutation) {
                mutationSlots.release();
            }
        }
    }

    private boolean allowMutation() {
        synchronized (rateLock) {
            long now = ticker.getAsLong();
            long cutoff = now - RATE_WINDOW_NANOS;
            while (!recentMutations.isEmpty() && recentMutations.peekFirst() <= cutoff) {
                recentMutations.removeFirst();
            }
            if (recentMutations.size() >= MAX_MUTATIONS_PER_MINUTE) {
                return false;
            }
            recentMutations.addLast(now);
            return true;
        }
    }

    private static boolean isBodyMethod(String method) {
        return "POST".equalsIgnoreCase(method)
                || "PUT".equalsIgnoreCase(method)
                || "PATCH".equalsIgnoreCase(method)
                || "DELETE".equalsIgnoreCase(method);
    }

    private static boolean containsAmbiguousPathSyntax(String requestUri) {
        return requestUri.indexOf('%') >= 0 || requestUri.indexOf(';') >= 0;
    }

    /** Build the same decoded, path-parameter-free form Spring uses for matching. */
    private static String canonicalPath(HttpServletRequest request) {
        RequestPath parsed = ServletRequestPathUtils.parseAndCache(request);
        StringBuilder path = new StringBuilder();
        for (PathContainer.Element element : parsed.pathWithinApplication().elements()) {
            if (element instanceof PathContainer.Separator) {
                path.append(element.value());
            } else if (element instanceof PathContainer.PathSegment segment) {
                path.append(segment.valueToMatch());
            }
        }
        return path.toString();
    }

    private static void writeJsonError(HttpServletResponse response, int status,
                                       String message, String retryAfter) throws IOException {
        byte[] body = ("{\"error\":\"" + message + "\"}").getBytes(StandardCharsets.UTF_8);
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json; charset=UTF-8");
        response.setHeader("Connection", "close");
        if (retryAfter != null) {
            response.setHeader("Retry-After", retryAfter);
        }
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
    }

    /**
     * Installs a lazy stream limit. Spring only consumes it after a handler is
     * selected, so unknown routes do not block here while their bodies arrive.
     */
    private static final class LimitedBodyRequest extends HttpServletRequestWrapper {
        private final HttpServletResponse response;
        private ServletInputStream limitedInputStream;

        private LimitedBodyRequest(HttpServletRequest request, HttpServletResponse response) {
            super(request);
            this.response = response;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (limitedInputStream == null) {
                limitedInputStream = new LimitedServletInputStream(super.getInputStream(), response);
            }
            return limitedInputStream;
        }

        @Override
        public BufferedReader getReader() throws IOException {
            String encoding = getCharacterEncoding();
            Charset charset = encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
            return new BufferedReader(new InputStreamReader(getInputStream(), charset));
        }
    }

    private static final class LimitedServletInputStream extends ServletInputStream {
        private final ServletInputStream delegate;
        private final HttpServletResponse response;
        private int bytesRead;
        private boolean overflow;

        private LimitedServletInputStream(ServletInputStream delegate, HttpServletResponse response) {
            this.delegate = delegate;
            this.response = response;
        }

        @Override
        public int read() throws IOException {
            if (bytesRead == MAX_REQUEST_BODY_BYTES) {
                return checkForOverflow();
            }
            int value = delegate.read();
            if (value != -1) bytesRead++;
            return value;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            if (length == 0) return 0;
            if (bytesRead == MAX_REQUEST_BODY_BYTES) {
                return checkForOverflow();
            }
            int allowed = Math.min(length, MAX_REQUEST_BODY_BYTES - bytesRead);
            int count = delegate.read(bytes, offset, allowed);
            if (count > 0) bytesRead += count;
            return count;
        }

        private int checkForOverflow() throws IOException {
            if (overflow) throw new RequestBodyTooLargeException();
            int extra = delegate.read();
            if (extra == -1) return -1;

            overflow = true;
            if (!response.isCommitted()) {
                response.resetBuffer();
                byte[] body = "{\"error\":\"Request body exceeds 16 KB.\"}"
                        .getBytes(StandardCharsets.UTF_8);
                response.setStatus(413);
                response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                response.setContentType("application/json; charset=UTF-8");
                response.setHeader("Connection", "close");
                response.setContentLength(body.length);
                response.getOutputStream().write(body);
                response.flushBuffer();
            }
            throw new RequestBodyTooLargeException();
        }

        @Override
        public boolean isFinished() {
            return delegate.isFinished();
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            throw new IllegalStateException("Asynchronous request reads are not supported.");
        }
    }

    private static final class RequestBodyTooLargeException extends IOException {
        private RequestBodyTooLargeException() {
            super("Request body exceeds 16 KB.");
        }
    }
}
