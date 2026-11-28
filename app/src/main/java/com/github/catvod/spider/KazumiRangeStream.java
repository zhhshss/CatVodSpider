package com.github.catvod.spider;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.Response;

/** Bounded, ordered byte ranges for an explicitly enabled progressive media URL. */
final class KazumiRangeStream extends InputStream {
    static final int CHUNK = 128 * 1024;
    private static final int FIRST_CHUNK = 16 * 1024;
    private static final Pattern REQUEST = Pattern.compile("bytes=([0-9]+)-([0-9]*)");
    private static final Pattern CONTENT = Pattern.compile("bytes ([0-9]+)-([0-9]+)/([0-9]+)");

    interface Transport {
        Part open(long start, long end, String validator, Control control) throws Exception;
    }

    static final class Part implements AutoCloseable {
        final Response response;
        private final Runnable release;
        Part(Response response, Runnable release) { this.response = response; this.release = release; }
        @Override public void close() { release.run(); }
    }

    static final class Control {
        private final Set<Call> calls = new HashSet<>();
        private boolean canceled;
        synchronized void add(Call call) throws InterruptedIOException {
            if (canceled) { call.cancel(); throw new InterruptedIOException("Media range canceled"); }
            calls.add(call);
        }
        synchronized void remove(Call call) { calls.remove(call); }
        synchronized void check() throws InterruptedIOException {
            if (canceled || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Media range canceled");
        }
        void cancel() {
            ArrayList<Call> pending;
            synchronized (this) { canceled = true; pending = new ArrayList<>(calls); calls.clear(); }
            for (Call call : pending) call.cancel();
        }
    }

    final long start, end, total;
    final int status;
    final String etag, mime;
    private final int parallel;
    private final Transport transport;
    private final Control control;
    private final Part initial;
    private final AtomicBoolean initialClaimed = new AtomicBoolean();
    private final Consumer<KazumiRangeStream> released;
    private final ArrayDeque<Future<byte[]>> pending = new ArrayDeque<>();
    private final Object lock = new Object();
    private ExecutorService workers;
    private long next;
    private byte[] current;
    private int position;
    private boolean started;
    private volatile boolean finished;
    private volatile boolean closed;

    static KazumiRangeStream open(String range, String ifRange, int parallel, Transport transport,
                                 Consumer<KazumiRangeStream> released) throws Exception {
        long start = 0, end = Long.MAX_VALUE;
        if (range != null) {
            Matcher match = REQUEST.matcher(range.trim());
            if (!match.matches()) return null; // Preserve suffix and multipart requests through the ordinary stream.
            try {
                start = Long.parseLong(match.group(1));
                if (!match.group(2).isEmpty()) end = Long.parseLong(match.group(2));
            } catch (NumberFormatException invalid) { return null; }
            if (end < start || end - start < CHUNK || start > Long.MAX_VALUE - CHUNK) return null;
        }
        if (ifRange != null && !strong(ifRange)) return null;
        Control control = new Control();
        Part first = null;
        boolean accepted = false;
        try {
            first = transport.open(start, Math.min(end, start + FIRST_CHUNK - 1), ifRange, control);
            Response response = first.response;
            long[] bounds = bounds(response);
            String etag = response.header("ETag", "");
            if (bounds == null || !strong(etag) || ifRange != null && !etag.equals(ifRange)) return null;
            long last = Math.min(end, bounds[2] - 1);
            if (last - start < CHUNK || !valid(response, start, start + FIRST_CHUNK - 1, bounds[2], etag)) return null;
            KazumiRangeStream stream = new KazumiRangeStream(start, last, bounds[2], range == null ? 200 : 206,
                    etag, response.header("Content-Type", "video/mp4"), parallel, transport, control, first, released);
            accepted = true;
            return stream;
        } finally {
            if (!accepted) { control.cancel(); if (first != null) first.close(); }
        }
    }

    private KazumiRangeStream(long start, long end, long total, int status, String etag, String mime,
                              int parallel, Transport transport, Control control, Part initial,
                              Consumer<KazumiRangeStream> released) {
        this.start = start; this.end = end; this.total = total; this.status = status;
        this.etag = etag; this.mime = mime; this.parallel = Math.max(2, Math.min(4, parallel));
        this.transport = transport; this.control = control; this.initial = initial; this.released = released;
        next = start;
    }

    private static boolean strong(String value) {
        return value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"") && value.indexOf('\n') < 0 && value.indexOf('\r') < 0;
    }

    private static long[] bounds(Response response) {
        if (response.code() != 206) return null;
        Matcher match = CONTENT.matcher(response.header("Content-Range", ""));
        if (!match.matches()) return null;
        try {
            long a = Long.parseLong(match.group(1)), b = Long.parseLong(match.group(2)), total = Long.parseLong(match.group(3));
            return a <= b && b < total ? new long[]{a, b, total} : null;
        } catch (NumberFormatException invalid) { return null; }
    }

    private static boolean valid(Response response, long start, long end, long total, String etag) {
        long[] range = bounds(response);
        return range != null && range[0] == start && range[1] == end && range[2] == total
                && etag.equals(response.header("ETag")) && response.body() != null
                && (response.body().contentLength() == -1 || response.body().contentLength() == end - start + 1)
                && response.header("Content-Encoding", "identity").equalsIgnoreCase("identity");
    }

    // Called only under lock. At most parallel blocks are queued, running, or awaiting consumption.
    private void fill() {
        if (closed) return;
        if (workers == null) workers = Executors.newFixedThreadPool(parallel, task -> {
            Thread thread = new Thread(task, "kazumi-media-range"); thread.setDaemon(true); return thread;
        });
        while (pending.size() < parallel && next <= end) {
            long offset = next;
            long last = offset + Math.min((offset == start ? FIRST_CHUNK : CHUNK) - 1L, end - offset);
            next = last + 1;
            pending.add(workers.submit(() -> block(offset, last)));
        }
    }

    private byte[] block(long offset, long last) throws Exception {
        Part opened;
        if (offset == start) {
            if (!initialClaimed.compareAndSet(false, true)) throw new InterruptedIOException("Initial media range canceled");
            opened = initial;
        } else {
            control.check(); opened = transport.open(offset, last, etag, control);
        }
        try (Part part = opened) {
            control.check();
            if (!valid(part.response, offset, last, total, etag)) throw new IOException("Media range or file version changed");
            byte[] bytes = new byte[(int) (last - offset + 1)];
            InputStream input = part.response.body().byteStream();
            int position = 0;
            while (position < bytes.length) {
                control.check();
                int count = input.read(bytes, position, bytes.length - position);
                if (count < 0) throw new IOException("Truncated media range");
                position += count;
            }
            if (input.read() != -1) throw new IOException("Oversized media range");
            return bytes;
        }
    }

    Object response() throws ReflectiveOperationException {
        // Use the host's existing fixed-length response API; do not combine Content-Length with chunked transfer.
        Class<?> nano = Class.forName("fi.iki.elonen.NanoHTTPD");
        Class<?> code = Class.forName("fi.iki.elonen.NanoHTTPD$Response$Status");
        Class<?> statusType = Class.forName("fi.iki.elonen.NanoHTTPD$Response$IStatus");
        Object value = code.getMethod("lookup", int.class).invoke(null, status);
        Object response = nano.getMethod("newFixedLengthResponse", statusType, String.class, InputStream.class, long.class)
                .invoke(null, value, mime, this, end - start + 1);
        java.lang.reflect.Method header = response.getClass().getMethod("addHeader", String.class, String.class);
        header.invoke(response, "Cache-Control", "no-store");
        header.invoke(response, "Accept-Ranges", "bytes");
        header.invoke(response, "ETag", etag);
        if (status == 206) header.invoke(response, "Content-Range", "bytes " + start + "-" + end + "/" + total);
        return response;
    }

    @Override public int read() throws IOException {
        byte[] one = new byte[1]; int count = read(one, 0, 1); return count < 0 ? -1 : one[0] & 255;
    }

    @Override public int read(byte[] bytes, int offset, int length) throws IOException {
        if (bytes == null) throw new NullPointerException();
        if (offset < 0 || length < 0 || offset > bytes.length - length) throw new IndexOutOfBoundsException();
        if (length == 0) return 0;
        if (finished) return -1;
        if (closed) throw new InterruptedIOException("Media range stream closed");
        if (current == null) {
            Future<byte[]> task;
            synchronized (lock) {
                if (!started) { started = true; fill(); }
                task = pending.peek();
            }
            if (task == null) { finished = true; close(); return -1; }
            try {
                current = task.get(35, TimeUnit.SECONDS); position = 0;
                synchronized (lock) { pending.remove(task); }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt(); close(); throw new InterruptedIOException("Media range interrupted");
            } catch (ExecutionException | TimeoutException | java.util.concurrent.CancellationException failure) {
                close(); throw new IOException("Media range download failed", failure);
            }
        }
        if (closed) throw new InterruptedIOException("Media range stream closed");
        int count = Math.min(length, current.length - position);
        System.arraycopy(current, position, bytes, offset, count); position += count;
        if (position == current.length) { current = null; synchronized (lock) { fill(); } }
        return count;
    }

    @Override public void close() {
        synchronized (lock) {
            if (closed) return;
            closed = true;
            for (Future<byte[]> task : pending) task.cancel(true);
            pending.clear();
            if (workers != null) workers.shutdownNow();
        }
        control.cancel();
        if (initialClaimed.compareAndSet(false, true)) initial.close();
        released.accept(this);
    }
}
