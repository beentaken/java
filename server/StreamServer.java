import java.io.*;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * Plain JDK server. Needs the "ffmpeg" program installed and on PATH.
 * Usage: java StreamServer <file.mp4> [port=5000] [numClients=2]
 *
 * Header : int width, int height, int sampleRate, int audioChannels
 * Packet : byte type (1=JPEG, 2=PCM s16be), long timestampMicros, int length, data
 */
public class StreamServer {
    static final int W = 640, H = 360, FPS = 25, RATE = 44100, CH = 2;
    static final int MAX_QUEUE = 600;

    static class ClientConn {
        final Socket socket;
        final BlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
        volatile boolean alive = true;

        ClientConn(Socket s) throws IOException {
            socket = s;
            s.setTcpNoDelay(true);
            Thread t = new Thread(() -> {
                try (OutputStream out = new BufferedOutputStream(s.getOutputStream(), 1 << 16)) {
                    while (alive) {
                        byte[] pkt = queue.take();
                        if (pkt.length == 0) break;
                        out.write(pkt);
                        if (queue.isEmpty()) out.flush();
                    }
                    out.flush();
                } catch (Exception e) {
                    System.out.println("Client dropped: " + s.getRemoteSocketAddress());
                } finally {
                    alive = false;
                    try { s.close(); } catch (IOException ignored) {}
                }
            });
            t.setDaemon(true);
            t.start();
        }

        void send(byte[] pkt) {
            if (!alive) return;
            if (queue.size() > MAX_QUEUE) { alive = false; return; }
            queue.add(pkt);
        }
    }

    static final List<ClientConn> clients = new ArrayList<>();

    static byte[] packet(byte type, long ts, byte[] data, int len) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(len + 13);
        DataOutputStream d = new DataOutputStream(bos);
        d.writeByte(type);
        d.writeLong(ts);
        d.writeInt(len);
        d.write(data, 0, len);
        return bos.toByteArray();
    }

    static void broadcast(byte[] pkt) {
        synchronized (clients) { for (ClientConn c : clients) c.send(pkt); }
    }

    static void sleepUntil(long startNanos, long tsMicros) throws InterruptedException {
        long waitMs = (startNanos + tsMicros * 1000L - System.nanoTime()) / 1_000_000L;
        if (waitMs > 0) Thread.sleep(waitMs);
    }

    static Process ffmpeg(String... args) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add("ffmpeg");
        cmd.add("-loglevel"); cmd.add("quiet");
        cmd.add("-nostdin");
        for (String a : args) cmd.add(a);
        return new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start();
    }

    public static void main(String[] args) throws Exception {
        String file = args.length > 0 ? args[0] : "video.mp4";
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 5000;
        int numClients = args.length > 2 ? Integer.parseInt(args[2]) : 2;

        // 1. Wait for clients
        try (ServerSocket server = new ServerSocket(port)) {
            System.out.println("Waiting for " + numClients + " clients on port " + port + " ...");
            while (clients.size() < numClients) {
                Socket s = server.accept();
                ClientConn c = new ClientConn(s);
                ByteArrayOutputStream hb = new ByteArrayOutputStream();
                DataOutputStream hd = new DataOutputStream(hb);
                hd.writeInt(W); hd.writeInt(H); hd.writeInt(RATE); hd.writeInt(CH);
                c.send(hb.toByteArray());
                synchronized (clients) { clients.add(c); }
                System.out.println("Client " + clients.size() + " connected: " + s.getRemoteSocketAddress());
            }
        }

        // 2. Start ffmpeg: one process for MJPEG video, one for raw PCM audio
        Process vp = ffmpeg("-i", file, "-an", "-vf", "scale=" + W + ":" + H, "-r", "" + FPS,
                "-q:v", "5", "-f", "image2pipe", "-vcodec", "mjpeg", "-");
        Process ap = ffmpeg("-i", file, "-vn", "-f", "s16be", "-acodec", "pcm_s16be",
                "-ar", "" + RATE, "-ac", "" + CH, "-");

        final long start = System.nanoTime() + 300_000_000L; // small head start

        // 3a. Video thread: split the MJPEG stream into individual JPEGs (FFD8 ... FFD9)
        Thread vt = new Thread(() -> {
            try (InputStream in = new BufferedInputStream(vp.getInputStream(), 1 << 16)) {
                ByteArrayOutputStream buf = new ByteArrayOutputStream(1 << 16);
                int prev = -1, b, frameNo = 0;
                boolean inFrame = false;
                while ((b = in.read()) != -1) {
                    if (!inFrame) {
                        if (prev == 0xFF && b == 0xD8) {
                            inFrame = true;
                            buf.reset();
                            buf.write(0xFF); buf.write(0xD8);
                        }
                    } else {
                        buf.write(b);
                        if (prev == 0xFF && b == 0xD9) {
                            inFrame = false;
                            long ts = frameNo++ * 1_000_000L / FPS;
                            byte[] jpg = buf.toByteArray();
                            sleepUntil(start, ts);
                            broadcast(packet((byte) 1, ts, jpg, jpg.length));
                        }
                    }
                    prev = b;
                }
            } catch (Exception e) { e.printStackTrace(); }
        });

        // 3b. Audio thread: 4096-byte chunks, timestamp from number of bytes sent
        Thread at = new Thread(() -> {
            try (InputStream in = new BufferedInputStream(ap.getInputStream(), 1 << 16)) {
                byte[] chunk = new byte[4096];
                long totalBytes = 0;
                int n;
                while ((n = in.readNBytes(chunk, 0, chunk.length)) > 0) {
                    n -= n % (CH * 2);
                    long ts = totalBytes * 1_000_000L / (RATE * CH * 2L);
                    sleepUntil(start, ts);
                    broadcast(packet((byte) 2, ts, chunk, n));
                    totalBytes += n;
                }
            } catch (Exception e) { e.printStackTrace(); }
        });

        vt.start(); at.start();
        vt.join(); at.join();

        synchronized (clients) { for (ClientConn c : clients) c.queue.add(new byte[0]); }
        Thread.sleep(1000);
        System.out.println("Done.");
    }
}
