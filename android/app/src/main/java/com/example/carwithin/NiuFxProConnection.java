package com.example.carwithin;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** TCP 11119 session used by the FX Pro five-inch instrument. */
final class NiuFxProConnection implements AutoCloseable {
    interface HostStore {
        String load();
        void save(String host);
    }

    private final P2pController.Route route;
    private final StreamProfile profile;
    private final MirrorSession.Listener listener;
    private final HostStore hostStore;
    private final int videoPort;
    private volatile Socket socket;
    private volatile OutputStream output;
    private volatile boolean closed;
    private volatile boolean closing;
    private volatile boolean sessionStarted;
    private volatile int statusCount;
    private volatile long lastStatusNanos = System.nanoTime();
    /** >0 while a TCP write is in flight; the watchdog treats a 3s stall as a dead/weak link. */
    private volatile long writeStartedNanos = 0L;
    private volatile boolean transportReported;
    private volatile Inet4Address discovered;
    private final Object writeLock = new Object();
    private final CountDownLatch stopAck = new CountDownLatch(1);
    private boolean stopSent;
    private final long stopAckTimeoutMs;
    private final long stopHeartbeatMs;
    private final long stopLingerMs;

    /** Official app constants for the cast socket: 3 retries, 2 s apart. */
    private static final int CONNECT_RETRIES = 3;
    private static final long RETRY_DELAY_MS = 2000L;
    private static final long READY_TIMEOUT_MS = 5000L;
    /** Official capture: 05 08 -> 06 08 took 15.5 s, with 05 09 every 4 s. */
    private static final long STOP_ACK_TIMEOUT_MS = 30000L;
    private static final long STOP_HEARTBEAT_MS = 4000L;
    private static final long STOP_LINGER_MS = 1500L;
    private static final long ACTIVE_HEARTBEAT_MS = 3000L;

    private final String preferredHost;

    NiuFxProConnection(android.content.Context context, P2pController.Route route,
                       StreamProfile profile, MirrorSession.Listener listener) {
        this(context, route, profile, listener, null);
    }

    NiuFxProConnection(android.content.Context context, P2pController.Route route,
                       StreamProfile profile, MirrorSession.Listener listener,
                       String preferredHost) {
        this(route, profile, listener, preferredHost,
            new SharedPreferencesHostStore(context.getApplicationContext()),
            NiuFxProProtocol.VIDEO_PORT);
    }

    NiuFxProConnection(P2pController.Route route, StreamProfile profile,
                       MirrorSession.Listener listener, String preferredHost,
                       HostStore hostStore, int videoPort) {
        this(route, profile, listener, preferredHost, hostStore, videoPort,
            STOP_ACK_TIMEOUT_MS, STOP_HEARTBEAT_MS, STOP_LINGER_MS);
    }

    NiuFxProConnection(P2pController.Route route, StreamProfile profile,
                       MirrorSession.Listener listener, String preferredHost,
                       HostStore hostStore, int videoPort, long stopAckTimeoutMs,
                       long stopHeartbeatMs, long stopLingerMs) {
        this.route = route;
        this.profile = profile;
        this.listener = listener;
        this.preferredHost = preferredHost;
        this.hostStore = hostStore;
        this.videoPort = videoPort;
        this.stopAckTimeoutMs = stopAckTimeoutMs;
        this.stopHeartbeatMs = stopHeartbeatMs;
        this.stopLingerMs = stopLingerMs;
    }

    private static final class SharedPreferencesHostStore implements HostStore {
        private static final String PREFS = "projection";
        private static final String KEY_LAST_HOST = "niu_fxpro_last_host";
        private final android.content.SharedPreferences preferences;

        private SharedPreferencesHostStore(android.content.Context context) {
            preferences = context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE);
        }

        @Override
        public String load() {
            return preferences.getString(KEY_LAST_HOST, null);
        }

        @Override
        public void save(String host) {
            preferences.edit().putString(KEY_LAST_HOST, host).apply();
        }
    }

    private Inet4Address addressOf(String host) {
        if (host == null || host.isEmpty()) return null;
        try {
            Inet4Address address = (Inet4Address) InetAddress.getByName(host);
            return sameSubnet(address, route.local()) ? address : null;
        } catch (IOException error) {
            return null;
        }
    }

    private Inet4Address savedHost() {
        String host = hostStore.load();
        if (host == null) return null;
        try {
            Inet4Address address = (Inet4Address) InetAddress.getByName(host);
            return sameSubnet(address, route.local()) ? address : null;
        } catch (IOException error) {
            return null;
        }
    }

    private void saveHost(Inet4Address address) {
        hostStore.save(address.getHostAddress());
    }

    void start() throws IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        IOException last = null;
        Inet4Address preferred = route.remote();
        boolean placeholder = preferred == null || preferred.equals(route.local());
        // The instrument keeps the address the hotspot handed it, so the last
        // confirmed host is tried first and the scan only runs when that fails.
        // The instrument reports its own address over BLE, and the official app
        // retries that address three times at two-second intervals before it
        // gives up.  Scanning only runs when no address was reported.
        Inet4Address reported = addressOf(preferredHost);
        if (reported != null) {
            listener.log("仪表报告的地址 " + reported.getHostAddress());
            for (int attempt = 0; attempt <= CONNECT_RETRIES && !closed; attempt++) {
                if (attempt > 0) {
                    listener.log("重试连接 " + reported.getHostAddress() + "（第 " + attempt + " 次）");
                    sleep(RETRY_DELAY_MS);
                    if (closed) break;
                }
                if (connectAndHandshake(reported)) return;
            }
            listener.log("仪表报告的地址三次重试均失败，改为扫描");
        }
        Inet4Address remembered = savedHost();
        if (remembered != null) {
            listener.log("尝试上次确认的仪表地址 " + remembered.getHostAddress());
            if (connectAndHandshake(remembered)) return;
        }
        while (!closed && System.nanoTime() < deadline) {
            Inet4Address target = null;
            if (!placeholder && sameSubnet(preferred, route.local())) {
                target = preferred;
            }
            if (target != null && connectAndHandshake(target)) return;
            if (scanForInstrument() != null) return;
            last = new IOException("没有找到开放 TCP " + videoPort + " 的小牛仪表");
            if (System.nanoTime() < deadline) sleep(400);
        }
        throw last != null ? last : new IOException("等待小牛仪表 11119 超时");
    }

    private boolean connectAndHandshake(Inet4Address target) {
        CountDownLatch ready = new CountDownLatch(1);
        Socket candidate = null;
        boolean success = false;
        try {
            candidate = new Socket();
            if (route.network() != null) route.network().bindSocket(candidate);
            candidate.bind(new InetSocketAddress(route.local(), 0));
            candidate.connect(new InetSocketAddress(target, videoPort), 1500);
            candidate.setTcpNoDelay(true);
            candidate.setSoTimeout(0);
            socket = candidate;
            output = candidate.getOutputStream();
            final Socket connected = candidate;
            Thread reader = new Thread(
                () -> readLoop(connected, ready),
                "NIU FX Pro reader"
            );
            reader.setDaemon(true);
            reader.start();
            // The official FX Pro capture contains one 05 07 control frame and
            // one 06 07 acknowledgement.  It does not send the NX-specific
            // 05 09 preamble, and it does not repeat 05 07 on the same socket.
            byte[] start = NiuFxProProtocol.control(7, 0);
            listener.log("小牛 TCP 启动帧 " + hex(start));
            synchronized (writeLock) {
                output.write(start);
                output.flush();
            }
            ready.await(READY_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (ready.getCount() == 0) {
                sessionStarted = true;
                discovered = target;
                lastStatusNanos = System.nanoTime();
                saveHost(target);
                listener.log("小牛 FX Pro 已连接 TCP " + target.getHostAddress()
                    + ":" + videoPort + " · " + profile.width() + "×"
                    + profile.height() + " / " + profile.fps() + "fps");
                startWatchdog(connected);
                success = true;
                return true;
            }
        } catch (IOException error) {
            listener.log("小牛候选 " + target.getHostAddress() + " 失败：" + error.getMessage());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } finally {
            if (!success) closeSocket();
        }
        listener.log("小牛候选 " + target.getHostAddress()
            + "：端口已开但未回就绪帧");
        return false;
    }

    private Inet4Address scanForInstrument() {
        Inet4Address local = route.local();
        if (local == null) return null;
        byte[] base = local.getAddress();
        ExecutorService pool = Executors.newFixedThreadPool(252);
        CompletionService<Inet4Address> completion = new ExecutorCompletionService<>(pool);
        int count = 0;
        for (int host = 2; host < 255; host++) {
            byte[] address = base.clone();
            address[3] = (byte) host;
            try {
                Inet4Address target = (Inet4Address) InetAddress.getByAddress(address);
                if (target.equals(local)) continue;
                completion.submit(() -> {
                    try (Socket probe = new Socket()) {
                        if (route.network() != null) route.network().bindSocket(probe);
                        probe.bind(new InetSocketAddress(local, 0));
                        probe.connect(new InetSocketAddress(target, videoPort), 150);
                        return target;
                    } catch (IOException error) {
                        return null;
                    }
                });
                count++;
            } catch (IOException ignored) {}
        }
        listener.log("扫描 " + local.getHostAddress() + "/24 的 TCP "
            + videoPort + "（" + count + " 个地址）");
        List<Inet4Address> candidates = new ArrayList<>();
        try {
            for (int index = 0; index < count; index++) {
                Future<Inet4Address> future = completion.take();
                Inet4Address found = future.get();
                if (found != null) candidates.add(found);
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException ignored) {
        } finally {
            pool.shutdownNow();
        }
        if (candidates.isEmpty()) return null;
        // The previously confirmed address is tried first so a reconnect does
        // not depend on the scan order.
        Inet4Address remembered = discovered;
        if (remembered != null && candidates.remove(remembered)) {
            candidates.add(0, remembered);
        }
        listener.log("发现 " + candidates.size() + " 个开放 11119 的设备，逐个验证就绪帧");
        for (Inet4Address candidate : candidates) {
            if (connectAndHandshake(candidate)) return candidate;
        }
        return null;
    }

    private static boolean sameSubnet(Inet4Address left, Inet4Address right) {
        if (left == null || right == null) return false;
        byte[] a = left.getAddress();
        byte[] b = right.getAddress();
        return a[0] == b[0] && a[1] == b[1] && a[2] == b[2];
    }

    private void readLoop(Socket source, CountDownLatch ready) {
        try {
            InputStream input = source.getInputStream();
            byte[] header = new byte[4];
            while (!closed && socket == source) {
                readFully(input, header);
                if ((header[0] & 0xFF) != 0x5A || (header[1] & 0xFF) != 0xA5) {
                    throw new IOException("小牛回复帧头无效");
                }
                int length = ((header[2] & 0xFF) << 8) | (header[3] & 0xFF);
                if (length < 5 || length > 8192) throw new IOException("小牛回复长度无效");
                byte[] rest = new byte[length];
                readFully(input, rest);
                listener.log("小牛 TCP RX " + hex(rest));
                int bodyLength = length - 3;
                int received = ((rest[bodyLength] & 0xFF) << 8) | (rest[bodyLength + 1] & 0xFF);
                byte[] prefix = new byte[4 + bodyLength];
                System.arraycopy(header, 0, prefix, 0, 4);
                System.arraycopy(rest, 0, prefix, 4, bodyLength);
                if (NiuFxProProtocol.crc16(prefix, 0, prefix.length) != received
                    || (rest[length - 1] & 0xFF) != 0x96) {
                    listener.log("小牛回复 CRC 校验失败");
                    continue;
                }
                if (bodyLength >= 2 && rest[0] == 6 && rest[1] == 7) {
                    ready.countDown();
                } else if (bodyLength >= 2 && rest[0] == 6 && rest[1] == 8) {
                    synchronized (writeLock) {
                        if (stopSent && socket == source) stopAck.countDown();
                    }
                } else if (bodyLength >= 2 && rest[0] == 6 && rest[1] == 9) {
                    lastStatusNanos = System.nanoTime();
                    statusCount++;
                }
            }
        } catch (IOException error) {
            if (!closed && !closing && sessionStarted && socket == source) {
                String detail = error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
                listener.log("小牛 TCP 读取结束：" + detail);
                reportTransportLost("仪表 Wi-Fi 已断开或 TCP 连接被关闭：" + detail);
            }
        }
    }

    void send(byte[] annexB, long timestampMs, boolean key) throws IOException {
        OutputStream current = output;
        Socket currentSocket = socket;
        if (closed || closing || current == null || currentSocket == null || currentSocket.isClosed()) {
            throw new IOException("小牛 TCP 通道已关闭");
        }
        synchronized (writeLock) {
            if (closed || closing) throw new IOException("小牛 TCP 通道已关闭");
            writeStartedNanos = System.nanoTime();
            try {
                NiuFxProProtocol.sendUnit(current, annexB, System.currentTimeMillis() / 1000);
                current.flush();
            } finally {
                writeStartedNanos = 0L;
            }
        }
    }

    int statusCount() {
        return statusCount;
    }

    /**
     * The instrument sends 06 09 about every two seconds while it is alive.
     * TCP can survive a Wi-Fi loss for a while, so this watchdog catches the
     * case where the socket is still open but the dashboard stopped answering.
     */
    private void startWatchdog(Socket source) {
        Thread watchdog = new Thread(() -> {
            long nextHeartbeat = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ACTIVE_HEARTBEAT_MS);
            while (!closed && !closing && socket == source) {
                sleep(1000);
                if (closed || closing || socket != source) return;
                long now = System.nanoTime();
                if (now >= nextHeartbeat) {
                    OutputStream current = output;
                    if (current != null) {
                        try {
                            synchronized (writeLock) {
                                if (!closed && !closing && socket == source && output == current) {
                                    current.write(NiuFxProProtocol.heartbeat());
                                    current.flush();
                                }
                            }
                        } catch (IOException error) {
                            reportTransportLost("小牛 TCP 心跳发送失败：" + error.getMessage());
                            return;
                        }
                    }
                    nextHeartbeat = now + TimeUnit.MILLISECONDS.toNanos(ACTIVE_HEARTBEAT_MS);
                }
                long writeStart = writeStartedNanos;
                if (writeStart != 0L && now - writeStart > TimeUnit.SECONDS.toNanos(3)) {
                    reportTransportLost("TCP 发送积压/停滞（Wi-Fi 链路弱）");
                    shutdownSocket();
                    return;
                }
                if (now - lastStatusNanos > TimeUnit.SECONDS.toNanos(8)) {
                    reportTransportLost("仪表 Wi-Fi 已断开（8 秒无 06 09 心跳）");
                    return;
                }
            }
        }, "NIU FX Pro watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    private void reportTransportLost(String reason) {
        if (closed || closing || transportReported) return;
        transportReported = true;
        listener.log("小牛连接中断：" + reason);
        listener.transportLost(reason);
    }

    private void shutdownSocket() {
        Socket current = socket;
        sessionStarted = false;
        socket = null;
        output = null;
        if (current != null) {
            try { current.close(); } catch (IOException ignored) {}
        }
    }

    private void closeSocket() {
        shutdownSocket();
    }

    /**
     * The official FX Pro capture does not close the TCP socket after 05 08.
     * It sends 05 09 every four seconds and waits for the instrument's 06 08
     * acknowledgement about 15.5 seconds later.  Closing immediately leaves
     * the last video frame frozen on the dashboard because the instrument
     * never finishes its exit transition.
     *
     * Keep the exit handshake on a daemon thread so the UI thread is not
     * blocked while the dashboard returns to its local screen.
     */
    @Override
    public void close() {
        Socket current;
        OutputStream out;
        synchronized (writeLock) {
            if (closed || closing) return;
            if (!sessionStarted) {
                closed = true;
                shutdownSocket();
                listener.exitFinished(NiuExitResult.NOT_STARTED, null);
                return;
            }
            closing = true;
            sessionStarted = false;
            current = socket;
            out = output;
            if (current == null || out == null) {
                closed = true;
                shutdownSocket();
                listener.exitFinished(NiuExitResult.CHANNEL_CLOSED, null);
                return;
            }
        }
        // Never do socket I/O on the caller thread: stopOutput() runs on the
        // main looper and Android throws NetworkOnMainThreadException here.
        Thread exit = new Thread(() -> awaitStopAck(current, out), "NIU FX Pro exit");
        exit.setDaemon(true);
        exit.start();
    }

    private void awaitStopAck(Socket current, OutputStream out) {
        NiuExitResult result = NiuExitResult.CHANNEL_CLOSED;
        String detail = null;
        try {
            synchronized (writeLock) {
                if (closed || socket != current || output != out) return;
                out.write(NiuFxProProtocol.control(8, 0));
                out.flush();
                stopSent = true;
            }
            listener.log("小牛 TCP 结束帧 05 08 00，等待仪表 06 08 确认");
            long started = System.nanoTime();
            long deadline = started + TimeUnit.MILLISECONDS.toNanos(stopAckTimeoutMs);
            long nextHeartbeat = started + TimeUnit.MILLISECONDS.toNanos(stopHeartbeatMs);
            while (!closed && System.nanoTime() < deadline) {
                if (stopAck.await(200, TimeUnit.MILLISECONDS)) {
                    result = NiuExitResult.ACKNOWLEDGED;
                    break;
                }
                long now = System.nanoTime();
                if (now >= nextHeartbeat && !closed) {
                    synchronized (writeLock) {
                        if (!closed && socket == current && output == out) {
                            if (stopAck.getCount() == 0) {
                                result = NiuExitResult.ACKNOWLEDGED;
                                break;
                            }
                            out.write(NiuFxProProtocol.heartbeat());
                            out.flush();
                            listener.log("小牛 TCP 心跳 05 09");
                        }
                    }
                    nextHeartbeat = now + TimeUnit.MILLISECONDS.toNanos(stopHeartbeatMs);
                }
            }
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            if (stopSent && stopAck.getCount() == 0) result = NiuExitResult.ACKNOWLEDGED;
            if (result == NiuExitResult.ACKNOWLEDGED) {
                listener.log("小牛仪表已确认结束投屏 06 08（" + elapsed + " ms）");
                sleep(stopLingerMs);
            } else if (!closed) {
                result = NiuExitResult.TIMED_OUT;
                listener.log("小牛仪表 " + (stopAckTimeoutMs / 1000) + " 秒内未回 06 08，强制关闭 TCP");
            }
        } catch (IOException error) {
            if (stopSent && stopAck.getCount() == 0) {
                result = NiuExitResult.ACKNOWLEDGED;
                listener.log("小牛退出确认已收到，后续写入失败：" + error.getMessage());
                sleep(stopLingerMs);
            } else {
                result = stopSent ? NiuExitResult.HEARTBEAT_FAILED : NiuExitResult.WRITE_FAILED;
                detail = error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
                listener.log((stopSent ? "小牛 TCP 心跳发送失败：" : "小牛 TCP 结束帧发送失败：") + detail);
            }
        } catch (InterruptedException error) {
            result = stopSent && stopAck.getCount() == 0
                ? NiuExitResult.ACKNOWLEDGED
                : NiuExitResult.INTERRUPTED;
            Thread.currentThread().interrupt();
        } catch (RuntimeException error) {
            result = stopSent ? NiuExitResult.HEARTBEAT_FAILED : NiuExitResult.WRITE_FAILED;
            detail = error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
            listener.log("小牛退出流程异常：" + detail);
        } finally {
            synchronized (writeLock) {
                if (stopSent && stopAck.getCount() == 0) result = NiuExitResult.ACKNOWLEDGED;
                closed = true;
                shutdownSocket();
            }
            listener.exitFinished(result, detail);
        }
    }

    private static String hex(byte[] data) {
        StringBuilder builder = new StringBuilder(data.length * 2);
        for (byte value : data) builder.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xFF));
        return builder.toString();
    }

    private static void readFully(InputStream input, byte[] buffer) throws IOException {
        int offset = 0;
        while (offset < buffer.length) {
            int read = input.read(buffer, offset, buffer.length - offset);
            if (read < 0) throw new EOFException("小牛连接已关闭");
            offset += read;
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }
}
