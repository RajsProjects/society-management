package com.Application.SocietyManagement.core.idempotency;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * HttpServletRequest wrapper that caches the request body in memory with an
 * enforced byte-level size limit so it can be read once for idempotency hashing
 * and replayed safely to Spring MVC without risking unbounded memory usage.
 */
public class CachedBodyHttpServletRequest extends HttpServletRequestWrapper {

    public static final int DEFAULT_MAX_BODY_SIZE = 1_048_576; // 1 MiB
    private static final int READ_BUFFER_SIZE = 8192;

    private final byte[] cachedBody;

    public CachedBodyHttpServletRequest(HttpServletRequest request) throws IOException {
        this(request, DEFAULT_MAX_BODY_SIZE);
    }

    public CachedBodyHttpServletRequest(HttpServletRequest request, int maxBodySize) throws IOException {
        super(request);
        int effectiveLimit = maxBodySize > 0 ? maxBodySize : DEFAULT_MAX_BODY_SIZE;
        this.cachedBody = readBoundedBody(request, effectiveLimit);
    }

    private static byte[] readBoundedBody(HttpServletRequest request, int maxBodySize) throws IOException {
        // Fast reject if declared Content-Length already exceeds limit (never allocate based on it)
        long declaredLength = request.getContentLengthLong();
        if (declaredLength > maxBodySize) {
            throw new PayloadTooLargeException(maxBodySize);
        }

        int initialCapacity = (declaredLength > 0 && declaredLength <= READ_BUFFER_SIZE)
                ? (int) declaredLength
                : Math.min(256, maxBodySize);
        ByteArrayOutputStream out = new ByteArrayOutputStream(initialCapacity);
        byte[] buffer = new byte[Math.min(READ_BUFFER_SIZE, maxBodySize)];
        long totalRead = 0L;

        InputStream in = request.getInputStream();
        int bytesRead;
        while ((bytesRead = in.read(buffer)) != -1) {
            if (totalRead + bytesRead > maxBodySize) {
                throw new PayloadTooLargeException(maxBodySize);
            }
            out.write(buffer, 0, bytesRead);
            totalRead += bytesRead;
        }
        return out.toByteArray();
    }

    @Override
    public ServletInputStream getInputStream() {
        ByteArrayInputStream byteArrayInputStream = new ByteArrayInputStream(this.cachedBody);
        return new ServletInputStream() {
            @Override
            public boolean isFinished() {
                return byteArrayInputStream.available() == 0;
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setReadListener(ReadListener readListener) {
                // Synchronous processing
            }

            @Override
            public int read() {
                return byteArrayInputStream.read();
            }

            @Override
            public int read(byte[] b, int off, int len) {
                return byteArrayInputStream.read(b, off, len);
            }
        };
    }

    @Override
    public BufferedReader getReader() {
        String encoding = getCharacterEncoding();
        Charset charset = (encoding != null && !encoding.isBlank())
                ? Charset.forName(encoding)
                : StandardCharsets.UTF_8;
        return new BufferedReader(new InputStreamReader(getInputStream(), charset));
    }

    public byte[] getCachedBody() {
        return this.cachedBody;
    }

    /**
     * Signals that the request body exceeded the configured maximum byte limit.
     */
    public static class PayloadTooLargeException extends IOException {
        private final int maxBodySize;

        public PayloadTooLargeException(int maxBodySize) {
            super("Request body exceeds maximum allowed size of " + maxBodySize + " bytes");
            this.maxBodySize = maxBodySize;
        }

        public int getMaxBodySize() {
            return maxBodySize;
        }
    }
}
