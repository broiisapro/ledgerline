package dev.ledgerline.api.idempotency;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.ByteArrayOutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * A response that buffers status, headers and bytes in memory until the wrapped transaction has
 * committed, so a retried request can discard a failed attempt's response and start with a fresh
 * buffer, and the bytes stored for idempotent replay are exactly the bytes sent (decision K12).
 * Nothing reaches the real response from this wrapper except through the filter's final write.
 */
final class BufferedResponse extends HttpServletResponseWrapper {

    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    private final ServletOutputStream output = new ServletOutputStream() {
        @Override
        public void write(int b) {
            buffer.write(b);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) {
            buffer.write(bytes, offset, length);
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setWriteListener(WriteListener writeListener) {
            throw new UnsupportedOperationException("the buffered response always accepts writes");
        }
    };
    private final PrintWriter writer = new PrintWriter(new OutputStreamWriter(buffer, StandardCharsets.UTF_8));

    /** Header lookups are case-insensitive; the first spelling seen is kept for the wire. */
    private final Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private int status = HttpServletResponse.SC_OK;

    BufferedResponse(HttpServletResponse response) {
        super(response);
    }

    @Override
    public void setStatus(int sc) {
        this.status = sc;
    }

    @Override
    public void sendError(int sc) {
        this.status = sc;
    }

    @Override
    public void sendError(int sc, String message) {
        this.status = sc;
    }

    @Override
    public int getStatus() {
        return status;
    }

    @Override
    public void setHeader(String name, String value) {
        if (value == null) {
            // Servlet semantics: a null value clears the header. DispatcherServlet relies on this
            // before resolving an exception (it sets Content-Type and Content-Disposition to null),
            // and storing a null in the header list would blow up when the filter copies the
            // allowlisted headers into the stored response.
            headers.remove(name);
            return;
        }
        List<String> values = new ArrayList<>();
        values.add(value);
        headers.put(name, values);
    }

    @Override
    public void addHeader(String name, String value) {
        if (value == null) {
            // as with setHeader: a null value never becomes a stored header
            return;
        }
        headers.computeIfAbsent(name, key -> new ArrayList<>()).add(value);
    }

    @Override
    public void setContentType(String type) {
        String existing = getHeader("Content-Type");
        if (existing != null && existing.toLowerCase(Locale.ROOT).contains("charset=")) {
            setHeader("Content-Type", type + existing.substring(existing.toLowerCase(Locale.ROOT).indexOf(";charset=")));
        } else {
            setHeader("Content-Type", type);
        }
    }

    @Override
    public void setCharacterEncoding(String charset) {
        String contentType = getHeader("Content-Type");
        if (contentType != null && !contentType.toLowerCase(Locale.ROOT).contains("charset=")) {
            setHeader("Content-Type", contentType + ";charset=" + charset);
        }
    }

    @Override
    public String getHeader(String name) {
        List<String> values = headers.get(name);
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    @Override
    public Collection<String> getHeaderNames() {
        return headers.keySet();
    }

    @Override
    public Collection<String> getHeaders(String name) {
        List<String> values = headers.get(name);
        return values == null ? List.of() : List.copyOf(values);
    }

    @Override
    public ServletOutputStream getOutputStream() {
        return output;
    }

    @Override
    public PrintWriter getWriter() {
        return writer;
    }

    @Override
    public void flushBuffer() {
        writer.flush();
    }

    /**
     * The container resets the buffer at the start of a forward dispatch; the buffer to reset is
     * this one, never the real response behind it.
     */
    @Override
    public void resetBuffer() {
        writer.flush();
        buffer.reset();
    }

    @Override
    public void reset() {
        resetBuffer();
        status = HttpServletResponse.SC_OK;
    }

    @Override
    public boolean isCommitted() {
        // the real response is untouched until the filter writes the committed attempt
        return false;
    }

    /** The exact bytes written by the handler. */
    byte[] bodyBytes() {
        writer.flush();
        return buffer.toByteArray();
    }

    /** The captured headers, in original case. */
    Map<String, List<String>> headerMap() {
        return new LinkedHashMap<>(headers);
    }
}
