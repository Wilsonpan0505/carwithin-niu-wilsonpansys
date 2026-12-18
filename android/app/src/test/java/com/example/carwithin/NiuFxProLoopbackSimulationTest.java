package com.example.carwithin;

import org.junit.Test;

import java.io.EOFException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Runs the production FX Pro TCP client against a loopback fake instrument.
 * This exercises socket discovery, the official 05 07/06 07 handshake, Annex-B
 * packet framing, and the delayed 05 08/05 09/06 08 shutdown conversation.
 */
public class NiuFxProLoopbackSimulationTest {
    @Test
    public void productionConnectionMatchesOfficialTcpConversation() throws Exception {
        Inet4Address loopback = (Inet4Address) InetAddress.getByName("127.0.0.1");
        ExecutorService executor = Executors.newSingleThreadExecutor();
        AtomicReference<String> savedHost = new AtomicReference<>();
        try (ServerSocket server = new ServerSocket(0, 1, loopback)) {
            Future<ObservedFrames> fakeCar = executor.submit(() -> observeFakeCar(server));
            NoopListener listener = new NoopListener();
            P2pController.Route route = new P2pController.Route(
                null, "lo0", loopback, loopback, null
            );
            NiuFxProConnection connection = new NiuFxProConnection(
                route,
                StreamProfile.niuFxPro(),
                listener,
                loopback.getHostAddress(),
                new NiuFxProConnection.HostStore() {
                    @Override
                    public String load() {
                        return null;
                    }

                    @Override
                    public void save(String host) {
                        savedHost.set(host);
                    }
                },
                server.getLocalPort(),
                2_000L,
                200L,
                50L
            );

            connection.start();
            connection.send(new byte[]{0, 0, 0, 1, 0x65, 0x11, 0x22}, 0, true);
            connection.close();

            ObservedFrames observed = fakeCar.get(10, TimeUnit.SECONDS);
            assertArrayEquals(new byte[]{5, 7, 0}, observed.start);
            assertTrue(observed.video.length > 13);
            assertArrayEquals(new byte[]{3, 5}, Arrays.copyOf(observed.video, 2));
            assertArrayEquals(new byte[]{5, 8, 0}, observed.stop);
            assertArrayEquals(new byte[]{5, 9, 0, 0, 0, 0, 1}, observed.heartbeat);
            assertEquals(1, observed.stopCount);
            assertEquals("127.0.0.1", savedHost.get());
            assertTrue(listener.exitDone.await(5, TimeUnit.SECONDS));
            assertEquals(NiuExitResult.ACKNOWLEDGED, listener.exitResult.get());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void missingExitAcknowledgementReportsTimeout() throws Exception {
        Inet4Address loopback = (Inet4Address) InetAddress.getByName("127.0.0.1");
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (ServerSocket server = new ServerSocket(0, 1, loopback)) {
            Future<?> fakeCar = executor.submit(() -> {
                try (Socket socket = server.accept()) {
                    InputStream input = socket.getInputStream();
                    OutputStream output = socket.getOutputStream();
                    assertArrayEquals(new byte[]{5, 7, 0}, body(readFrame(input)));
                    output.write(NiuFxProProtocol.frame(new byte[]{6, 7, 0, 0}));
                    output.flush();
                    assertArrayEquals(new byte[]{5, 8, 0}, body(readFrame(input)));
                    readFrame(input);
                    while (input.read() >= 0) {}
                }
                return null;
            });
            NoopListener listener = new NoopListener();
            P2pController.Route route = new P2pController.Route(
                null, "lo0", loopback, loopback, null
            );
            NiuFxProConnection connection = new NiuFxProConnection(
                route,
                StreamProfile.niuFxPro(),
                listener,
                loopback.getHostAddress(),
                new NiuFxProConnection.HostStore() {
                    @Override
                    public String load() {
                        return null;
                    }

                    @Override
                    public void save(String host) {}
                },
                server.getLocalPort(),
                300L,
                100L,
                0L
            );

            connection.start();
            connection.close();

            assertTrue(listener.exitDone.await(5, TimeUnit.SECONDS));
            assertEquals(NiuExitResult.TIMED_OUT, listener.exitResult.get());
            fakeCar.get(5, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    private static ObservedFrames observeFakeCar(ServerSocket server) throws Exception {
        try (Socket socket = server.accept()) {
            socket.setSoTimeout(5_000);
            InputStream input = socket.getInputStream();
            OutputStream output = socket.getOutputStream();

            byte[] startFrame = readFrame(input);
            byte[] start = body(startFrame);
            assertEquals(10, startFrame.length);

            output.write(NiuFxProProtocol.frame(new byte[]{6, 7, 0, 0}));
            output.flush();

            byte[] video = body(readFrame(input));
            byte[] stop = body(readFrame(input));
            byte[] heartbeat = body(readFrame(input));

            output.write(NiuFxProProtocol.frame(new byte[]{6, 8, 0, 0}));
            output.flush();

            byte[] extra = null;
            try {
                extra = body(readFrame(input));
            } catch (EOFException ignored) {
            }
            assertEquals("the FX Pro path must send exactly one 05 08", null, extra);
            return new ObservedFrames(start, video, stop, heartbeat, 1);
        }
    }

    private static byte[] readFrame(InputStream input) throws Exception {
        byte[] header = readFully(input, 4);
        if ((header[0] & 0xff) != 0x5a || (header[1] & 0xff) != 0xa5) {
            throw new AssertionError("invalid frame magic");
        }
        int length = ((header[2] & 0xff) << 8) | (header[3] & 0xff);
        byte[] rest = readFully(input, length);
        byte[] frame = new byte[4 + length];
        System.arraycopy(header, 0, frame, 0, 4);
        System.arraycopy(rest, 0, frame, 4, length);
        return frame;
    }

    private static byte[] readFully(InputStream input, int length) throws Exception {
        byte[] data = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = input.read(data, offset, length - offset);
            if (read < 0) throw new EOFException();
            offset += read;
        }
        return data;
    }

    private static byte[] body(byte[] frame) {
        int length = ((frame[2] & 0xff) << 8) | (frame[3] & 0xff);
        int bodyLength = length - 3;
        return Arrays.copyOfRange(frame, 4, 4 + bodyLength);
    }

    private record ObservedFrames(byte[] start, byte[] video, byte[] stop,
                                  byte[] heartbeat, int stopCount) {}

    private static final class NoopListener implements MirrorSession.Listener {
        private final CountDownLatch exitDone = new CountDownLatch(1);
        private final AtomicReference<NiuExitResult> exitResult = new AtomicReference<>();

        @Override
        public void log(String message) {}

        @Override
        public void stats(String message) {}

        @Override
        public void finished() {}

        @Override
        public void exitFinished(NiuExitResult result, String detail) {
            exitResult.set(result);
            exitDone.countDown();
        }
    }
}
