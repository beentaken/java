import java.io.*;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * Plain JDK server (needs "ffmpeg" on PATH). Controlled from the server console.
 * Usage: java StreamServer <file-or-folder> [port=5000] [numClients=2] [controlPort=5001]
 * The server keeps running until 'quit' / Stop server: players can join or leave at any time,
 * videos can be uploaded from ControlPanel (saved into the folder), and playback can be replayed.
 * ControlPanel.java connects to controlPort (line-based text protocol: same commands as the console, plus 'state').
 * If a folder is given, every video in it is played in name order (playlist).
 *
 * Header : int width, int height, int sampleRate, int audioChannels
 * Packet : byte type (1=JPEG, 2=PCM s16be), long timestampMicros, int length, data
 *
 * Console commands: pause | play | play <n> | next | prev | restart | seek <sec> | seek +/-<sec>
 *                   list | reload | loop | status | help | quit
 */
public class StreamServer {
    static final int W = 640, H = 360, FPS = 25, RATE = 44100, CH = 2;
    static final int MAX_QUEUE = 600;

    // ---------------- client connections ----------------
    static class ClientConn {
        final Socket socket;
        final BlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
        volatile boolean alive = true;
        volatile boolean preview;      // ControlPanel video preview: gets video only, not counted as a player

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
            // Watcher: the player never sends data, so read() returning means it disconnected.
            Thread w = new Thread(() -> {
                try { while (s.getInputStream().read() != -1) { /* ignore */ } } catch (IOException ignored) {}
                if (alive) System.out.println("Player disconnected: " + s.getRemoteSocketAddress());
                alive = false;
                queue.add(new byte[0]);          // wake the sender thread so it ends
                try { s.close(); } catch (IOException ignored) {}
            });
            w.setDaemon(true);
            w.start();
        }

        void send(byte[] pkt) {
            if (!alive) return;
            if (preview && pkt.length > 0 && pkt[0] == 2) return;   // no audio for previews (the header starts with 0)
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

    // ---------------- playback state (all guarded by lock) ----------------
    static final Object lock = new Object();
    static String file;                       // current track
    static String source;                     // file or folder given on the command line
    static List<String> playlist = new ArrayList<>();
    static int index;                         // current track in playlist
    static boolean loop;                      // repeat the playlist
    static volatile boolean started;          // playback has begun (all players connected)
    static int needClients;
    static volatile double curDuration;       // seconds, 0 = unknown
    static long t0;              // nanoTime origin of the stream clock
    static long pausedTotal;     // total nanos spent paused
    static long pauseStart;      // nanoTime when the current pause began
    static boolean paused;
    static boolean quit;
    static boolean ended;        // current session reached end of file
    static int gen;              // session generation (bumped on seek/restart)
    static int doneLoops;
    static Process vp, ap;
    static long streamBase;      // stream time (micros) where the current session starts
    static double seekPos;       // media position (s) where the current session starts
    static long lastAudioEnd;    // stream time (micros) of the end of the audio sent so far

    static long nowStreamMicros() {
        synchronized (lock) {
            long ref = paused ? pauseStart : System.nanoTime();
            return (ref - t0 - pausedTotal) / 1000L;
        }
    }

    /** Sleeps until stream time ts (micros). Returns false if the session was replaced / server quit. */
    static boolean waitFor(int myGen, long ts) throws InterruptedException {
        synchronized (lock) {
            while (true) {
                if (quit || myGen != gen) return false;
                if (paused) { lock.wait(); continue; }
                long waitNanos = (t0 + pausedTotal + ts * 1000L) - System.nanoTime();
                if (waitNanos <= 0) return true;
                lock.wait(waitNanos / 1_000_000L, (int) (waitNanos % 1_000_000L));
            }
        }
    }

    static void setPaused(boolean p) {
        synchronized (lock) {
            if (p == paused) return;
            if (p) pauseStart = System.nanoTime();
            else pausedTotal += System.nanoTime() - pauseStart;
            paused = p;
            lock.notifyAll();
        }
    }

    static boolean isCurrent(int myGen) { synchronized (lock) { return myGen == gen && !quit; } }

    static void onLoopEnd(int myGen) {
        boolean advance = false;
        synchronized (lock) {
            if (myGen != gen || quit) return;
            if (++doneLoops < 2) return;
            if (index + 1 < playlist.size()) { index++; advance = true; }
            else if (loop && !playlist.isEmpty()) { index = 0; advance = true; }
            else {
                ended = true;
                System.out.println("Playlist finished. Type 'restart', 'play <n>', 'seek <sec>' or 'quit'.");
                lock.notifyAll();
            }
        }
        if (advance) {
            try { Thread.sleep(200); startSession(0); } catch (Exception e) { e.printStackTrace(); }
        }
    }

    /** Reads the video length with ffprobe (comes with ffmpeg) in the background. */
    static void probeDuration(final String f) {
        curDuration = 0;
        Thread t = new Thread(() -> {
            try {
                Process pr = new ProcessBuilder("ffprobe", "-v", "error", "-show_entries", "format=duration",
                        "-of", "csv=p=0", f).redirectError(ProcessBuilder.Redirect.DISCARD).start();
                String out = new String(pr.getInputStream().readAllBytes()).trim();
                pr.waitFor();
                double d = Double.parseDouble(out);
                synchronized (lock) { if (f.equals(file)) curDuration = d; }
            } catch (Exception ignored) {}
        });
        t.setDaemon(true);
        t.start();
    }

    // ---------------- control port (used by ControlPanel) ----------------
    static String stateLine() {
        int conn = aliveCount();
        synchronized (lock) {
            String st = !started ? "WAITING" : ended ? "FINISHED" : paused ? "PAUSED" : "PLAYING";
            StringBuilder names = new StringBuilder();
            for (int i = 0; i < playlist.size(); i++) {
                if (i > 0) names.append('|');
                names.append(new File(playlist.get(i)).getName().replace('|', '_').replace('\t', ' '));
            }
            return "STATE\t" + st + "\t" + (index + 1)
                    + "\t" + String.format(java.util.Locale.ROOT, "%.1f", currentPos())
                    + "\t" + String.format(java.util.Locale.ROOT, "%.1f", curDuration)
                    + "\t" + (loop ? 1 : 0) + "\t" + conn + "\t" + needClients + "\t" + names;
        }
    }

    static void serveControl(Socket s) {
        try (s) {
            InputStream in = new BufferedInputStream(s.getInputStream(), 1 << 16);
            PrintWriter w = new PrintWriter(new OutputStreamWriter(s.getOutputStream(), "UTF-8"), true);
            String line;
            while ((line = readLineRaw(in)) != null) {
                line = line.trim();
                if (line.equals("state")) { w.println(stateLine()); continue; }
                if (line.startsWith("upload ")) {
                    String r = receiveUpload(line, in);
                    w.println(r);
                    if (r.startsWith("ERR")) break;      // body may be unread: close the connection
                    continue;
                }
                if (!started) { w.println("ERR waiting for players to connect"); continue; }
                try { handle(line); w.println("OK"); }
                catch (Exception e) { w.println("ERR " + e.getMessage()); }
            }
        } catch (IOException ignored) {}
    }

    static void controlServer(int port) throws IOException {
        final ServerSocket ss = new ServerSocket(port);
        Thread acc = new Thread(() -> {
            while (true) {
                try {
                    Socket c = ss.accept();
                    Thread t = new Thread(() -> serveControl(c));
                    t.setDaemon(true);
                    t.start();
                } catch (IOException e) { return; }
            }
        });
        acc.setDaemon(true);
        acc.start();
        System.out.println("Control port: " + port + " (use ControlPanel)");
    }

    static boolean isVideo(String name) {
        String n = name.toLowerCase();
        return n.endsWith(".mp4") || n.endsWith(".m4v") || n.endsWith(".mkv")
                || n.endsWith(".mov") || n.endsWith(".avi") || n.endsWith(".webm");
    }

    static void reloadPlaylist() {
        List<String> fresh = scan(source);
        boolean restart = false;
        synchronized (lock) {
            boolean wasEmpty = playlist.isEmpty();
            String cur = wasEmpty ? null : playlist.get(index);
            playlist = fresh;
            int i = cur == null ? -1 : fresh.indexOf(cur);
            index = i >= 0 ? i : Math.min(index, Math.max(0, fresh.size() - 1));
            System.out.println("Playlist reloaded: " + fresh.size() + " video(s). The current track keeps playing.");
            if (wasEmpty && !fresh.isEmpty() && started) { index = 0; restart = true; }
        }
        if (restart) {
            try { startSession(0); setPaused(false); } catch (IOException e) { e.printStackTrace(); }
        }
    }

    /** Receives "upload <size> <name>" + <size> raw bytes and saves the video into the playlist folder. */
    static String receiveUpload(String line, InputStream in) {
        try {
            String[] p = line.split("\\s+", 3);
            if (p.length < 3) return "ERR usage: upload <size> <name>";
            long size = Long.parseLong(p[1]);
            String name = new File(p[2].replace('\\', '/')).getName();
            if (size <= 0) return "ERR empty file";
            if (!isVideo(name)) return "ERR unsupported file type (use mp4, m4v, mkv, mov, avi, webm)";
            File dir = new File(source);
            if (!dir.isDirectory()) return "ERR the server was not started with a folder";
            int dot = name.lastIndexOf('.');
            String base = name.substring(0, dot), ext = name.substring(dot);
            File dest = new File(dir, name);
            for (int n = 1; dest.exists(); n++) dest = new File(dir, base + " (" + n + ")" + ext);
            File part = new File(dir, dest.getName() + ".part");
            System.out.println("Receiving upload: " + dest.getName() + " (" + size + " bytes)");
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(part), 1 << 16)) {
                byte[] buf = new byte[1 << 16];
                long left = size;
                while (left > 0) {
                    int r = in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (r < 0) throw new EOFException("connection closed");
                    out.write(buf, 0, r);
                    left -= r;
                }
            } catch (IOException e) {
                part.delete();
                return "ERR upload failed: " + e.getMessage();
            }
            if (!part.renameTo(dest)) { part.delete(); return "ERR cannot save file"; }
            reloadPlaylist();
            return "OK saved " + dest.getName();
        } catch (Exception e) {
            return "ERR " + e.getMessage();
        }
    }

    static String readLineRaw(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 4096) throw new IOException("line too long");
        }
        if (c == -1 && b.size() == 0) return null;
        return b.toString("UTF-8");
    }

    static void addClient(Socket s) throws IOException {
        // A ControlPanel preview announces itself with the byte 'P'; normal players send nothing.
        boolean preview = false;
        try {
            s.setSoTimeout(300);
            int b = s.getInputStream().read();
            if (b == -1) { s.close(); return; }
            preview = (b == 'P');
        } catch (java.net.SocketTimeoutException e) {
            // normal player
        }
        s.setSoTimeout(0);
        ClientConn c = new ClientConn(s);
        c.preview = preview;
        ByteArrayOutputStream hb = new ByteArrayOutputStream();
        DataOutputStream hd = new DataOutputStream(hb);
        hd.writeInt(W); hd.writeInt(H); hd.writeInt(RATE); hd.writeInt(CH);
        c.send(hb.toByteArray());
        synchronized (clients) { clients.removeIf(x -> !x.alive); clients.add(c); }
        System.out.println((preview ? "Preview window" : "Player") + " connected: " + s.getRemoteSocketAddress() + " (" + aliveCount() + " players online)");
    }

    static int aliveCount() {
        synchronized (clients) { return (int) clients.stream().filter(c -> c.alive && !c.preview).count(); }
    }

    static List<String> scan(String path) {
        File f = new File(path);
        List<String> out = new ArrayList<>();
        if (f.isDirectory()) {
            File[] fs = f.listFiles();
            if (fs != null) {
                for (File x : fs) {
                    if (x.isFile() && isVideo(x.getName())) out.add(x.getPath());
                }
            }
            out.sort(String.CASE_INSENSITIVE_ORDER);
        } else {
            out.add(path);
        }
        return out;
    }

    static void gotoTrack(int i) throws IOException {
        synchronized (lock) {
            int n = playlist.size();
            if (n == 0) return;
            index = ((i % n) + n) % n;
        }
        startSession(0);
        setPaused(false);
    }

    static Process ffmpeg(String... args) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add("ffmpeg"); cmd.add("-loglevel"); cmd.add("quiet"); cmd.add("-nostdin");
        for (String a : args) cmd.add(a);
        return new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start();
    }

    static void killProcs() {
        if (vp != null) vp.destroyForcibly();
        if (ap != null) ap.destroyForcibly();
    }

    /** (Re)starts decoding from media position pos (seconds). */
    static void startSession(double pos) throws IOException {
        final int myGen;
        final long base;
        final Process v, a;
        synchronized (lock) {
            if (playlist.isEmpty()) {
                gen++;
                killProcs();
                ended = true;
                System.out.println("No videos in the playlist yet. Upload one from the control panel.");
                lock.notifyAll();
                return;
            }
            gen++;
            myGen = gen;
            ended = false;
            doneLoops = 0;
            killProcs();
            file = playlist.get(index);
            probeDuration(file);
            System.out.println("Now playing [" + (index + 1) + "/" + playlist.size() + "]: " + new File(file).getName());
            base = lastAudioEnd;           // keep the audio timeline continuous
            streamBase = base;
            seekPos = pos;
            String ss = String.valueOf(pos);
            vp = ffmpeg("-ss", ss, "-i", file, "-an", "-vf", "scale=" + W + ":" + H + ":force_original_aspect_ratio=decrease,pad=" + W + ":" + H + ":(ow-iw)/2:(oh-ih)/2", "-r", "" + FPS,
                    "-q:v", "5", "-f", "image2pipe", "-vcodec", "mjpeg", "-");
            ap = ffmpeg("-ss", ss, "-i", file, "-vn", "-f", "s16be", "-acodec", "pcm_s16be",
                    "-ar", "" + RATE, "-ac", "" + CH, "-");
            v = vp; a = ap;
            lock.notifyAll();
        }
        Thread vt = new Thread(() -> videoLoop(myGen, v, base), "video-" + myGen);
        Thread at = new Thread(() -> audioLoop(myGen, a, base), "audio-" + myGen);
        vt.setDaemon(true); at.setDaemon(true);
        vt.start(); at.start();
    }

    static void videoLoop(int myGen, Process p, long base) {
        try (InputStream in = new BufferedInputStream(p.getInputStream(), 1 << 16)) {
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
                        long ts = base + frameNo++ * 1_000_000L / FPS;
                        byte[] jpg = buf.toByteArray();
                        if (!waitFor(myGen, ts)) return;
                        broadcast(packet((byte) 1, ts, jpg, jpg.length));
                    }
                }
                prev = b;
            }
            onLoopEnd(myGen);
        } catch (Exception e) {
            if (isCurrent(myGen)) e.printStackTrace();
        }
    }

    static void audioLoop(int myGen, Process p, long base) {
        try (InputStream in = new BufferedInputStream(p.getInputStream(), 1 << 16)) {
            byte[] chunk = new byte[4096];
            long total = 0;
            int n;
            while ((n = in.readNBytes(chunk, 0, chunk.length)) > 0) {
                n -= n % (CH * 2);
                long ts = base + total * 1_000_000L / (RATE * CH * 2L);
                if (!waitFor(myGen, ts)) return;
                broadcast(packet((byte) 2, ts, chunk, n));
                total += n;
                synchronized (lock) {
                    if (myGen == gen) lastAudioEnd = base + total * 1_000_000L / (RATE * CH * 2L);
                }
            }
            onLoopEnd(myGen);
        } catch (Exception e) {
            if (isCurrent(myGen)) e.printStackTrace();
        }
    }

    // ---------------- console control ----------------
    static double currentPos() {
        synchronized (lock) {
            return seekPos + Math.max(0, lastAudioEnd - streamBase) / 1e6;
        }
    }

    static String fmt(double s) {
        int t = (int) s;
        return String.format("%02d:%02d", t / 60, t % 60);
    }

    static void printHelp() {
        System.out.println("Commands: pause | play | play <n> | next | prev | restart | seek <sec> | seek +/-<sec>");
        System.out.println("          list | reload | loop | status | quit");
    }

    static void handle(String line) throws Exception {
        String[] p = line.trim().split("\\s+");
        if (p[0].isEmpty()) return;
        switch (p[0].toLowerCase()) {
            case "pause": setPaused(true); System.out.println("Paused at " + fmt(currentPos())); break;
            case "play": case "resume":
                if (p.length > 1) {
                    int n = Integer.parseInt(p[1]);
                    int size; synchronized (lock) { size = playlist.size(); }
                    if (n < 1 || n > size) { System.out.println("Track number must be 1.." + size); break; }
                    gotoTrack(n - 1);
                } else { setPaused(false); System.out.println("Playing"); }
                break;
            case "next": { int cur; synchronized (lock) { cur = index; } gotoTrack(cur + 1); break; }
            case "prev": { int cur; synchronized (lock) { cur = index; } gotoTrack(cur - 1); break; }
            case "loop": {
                synchronized (lock) { loop = !loop; System.out.println("Loop " + (loop ? "ON" : "OFF")); }
                break;
            }
            case "list": {
                synchronized (lock) {
                    for (int i = 0; i < playlist.size(); i++)
                        System.out.println((i == index ? " > " : "   ") + (i + 1) + ". " + new File(playlist.get(i)).getName());
                }
                break;
            }
            case "reload": reloadPlaylist(); break;
            case "restart": startSession(0); setPaused(false); System.out.println("Restarted"); break;
            case "seek": {
                if (p.length < 2) { System.out.println("Usage: seek <sec> | seek +10 | seek -10"); break; }
                double target = p[1].startsWith("+") || p[1].startsWith("-")
                        ? currentPos() + Double.parseDouble(p[1])
                        : Double.parseDouble(p[1]);
                target = Math.max(0, target);
                startSession(target);
                System.out.println("Seek to " + fmt(target));
                break;
            }
            case "status": {
                boolean pz, en; String name;
                synchronized (lock) { pz = paused; en = ended; name = new File(file).getName(); }
                int n = aliveCount();
                System.out.println((en ? "Finished" : pz ? "Paused" : "Playing") + " " + name + " at " + fmt(currentPos())
                        + ", clients connected: " + n);
                break;
            }
            case "help": printHelp(); break;
            case "quit": case "exit": shutdown(); break;
            default: System.out.println("Unknown command. "); printHelp();
        }
    }

    static void shutdown() throws InterruptedException {
        synchronized (lock) { quit = true; killProcs(); lock.notifyAll(); }
        synchronized (clients) { for (ClientConn c : clients) c.queue.add(new byte[0]); }
        Thread.sleep(1000);
        System.out.println("Bye.");
        System.exit(0);
    }

    public static void main(String[] args) throws Exception {
        source = args.length > 0 ? args[0] : "media";
        playlist = scan(source);
        if (playlist.isEmpty()) System.out.println("No video files found in: " + source + " (upload one from the control panel)");
        System.out.println("Playlist (" + playlist.size() + " video(s)):");
        for (int i = 0; i < playlist.size(); i++) System.out.println("  " + (i + 1) + ". " + new File(playlist.get(i)).getName());
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 5000;
        int numClients = args.length > 2 ? Integer.parseInt(args[2]) : 2;
        int ctrlPort = args.length > 3 ? Integer.parseInt(args[3]) : 5001;
        needClients = numClients;
        controlServer(ctrlPort);

        // 1. Accept players for as long as the server runs; start once enough have connected
        final ServerSocket server = new ServerSocket(port);
        Thread acceptor = new Thread(() -> {
            while (true) {
                try { addClient(server.accept()); } catch (IOException e) { return; }
            }
        });
        acceptor.setDaemon(true);
        acceptor.start();
        System.out.println("Waiting for " + numClients + " player(s) on port " + port + " ...");
        while (aliveCount() < numClients) Thread.sleep(200);

        // 2. Start playback (stream clock starts 300 ms in the future as a head start)
        t0 = System.nanoTime() + 300_000_000L;
        startSession(0);
        started = true;
        printHelp();

        // 3. Console loop
        BufferedReader con = new BufferedReader(new InputStreamReader(System.in));
        String line;
        while ((line = con.readLine()) != null) {
            try { handle(line); } catch (NumberFormatException e) { System.out.println("Bad number."); }
        }
        // No console attached (stdin closed): keep running until "quit" arrives from the control panel.
        synchronized (lock) { while (!quit) lock.wait(); }
    }
}
