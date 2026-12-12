import javax.imageio.ImageIO;
import javax.sound.sampled.*;
import javax.swing.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.Socket;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/** Usage: java PlayerClient [host=localhost] [port=5000] */
public class PlayerClient {
    record Pkt(long ts, byte[] data) {}

    static volatile BufferedImage current;
    static SourceDataLine line;
    static long wallStart;
    static volatile long written;   // audio bytes written to the line
    static volatile long audioBase = -1; // stream time of the first audio packet (lets late joiners sync)
    static volatile boolean audioOk; // false = no usable sound device, play video only

    /** Audio clock = how much audio has really been played (stops during pauses). */
    static long audioClockMicros(int rate, int ch) {
        long queued = line.getBufferSize() - line.available();
        long played = Math.max(0, written - queued);
        return audioBase + played * 1_000_000L / ((long) rate * ch * 2);
    }

    public static void main(String[] args) throws Exception {
        String host = args.length > 0 ? args[0] : "localhost";
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 5000;

        Socket socket = new Socket(host, port);
        socket.setTcpNoDelay(true);
        DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 1 << 16));

        int w = in.readInt(), h = in.readInt(), rate = in.readInt(), ch = in.readInt();
        System.out.printf("Stream: %dx%d, %d Hz, %d ch%n", w, h, rate, ch);

        // Audio output
        if (ch > 0) {
            try {
                // little-endian: the format that Linux/ALSA/PulseAudio devices accept
                AudioFormat fmt = new AudioFormat(rate, 16, ch, true, false);
                line = AudioSystem.getSourceDataLine(fmt);
                line.open(fmt, rate * ch * 2 / 2);   // ~0.5 s buffer
                line.start();
                audioOk = true;
            } catch (Exception e) {
                System.out.println("WARNING: no usable sound device (" + e.getMessage() + ")");
                System.out.println("         Playing VIDEO ONLY.");
            }
        }

        // Video window
        JPanel panel = new JPanel() {
            @Override protected void paintComponent(Graphics g) {
                super.paintComponent(g);
                BufferedImage img = current;
                if (img != null) g.drawImage(img, 0, 0, getWidth(), getHeight(), null);
            }
        };
        panel.setPreferredSize(new Dimension(w, h));
        SwingUtilities.invokeAndWait(() -> {
            JFrame f = new JFrame("TCP Video Player - " + host + ":" + port);
            f.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
            f.add(panel);
            f.pack();
            f.setVisible(true);
        });

        BlockingQueue<Pkt> videoQ = new ArrayBlockingQueue<>(300);
        BlockingQueue<Pkt> audioQ = new ArrayBlockingQueue<>(300);
        wallStart = System.nanoTime();

        // Audio thread: writing blocks while the line buffer is full -> acts as the clock
        Thread audioT = new Thread(() -> {
            try {
                while (true) {
                    Pkt p = audioQ.take();
                    if (p.data.length == 0) break;
                    byte[] d = p.data;
                    for (int i = 0; i + 1 < d.length; i += 2) {   // big-endian -> little-endian
                        byte t = d[i]; d[i] = d[i + 1]; d[i + 1] = t;
                    }
                    line.write(d, 0, d.length);
                    written += p.data.length;
                }
                if (audioOk) line.drain();
            } catch (InterruptedException ignored) {}
        });
        audioT.setDaemon(true);
        if (audioOk) audioT.start();

        // Video thread: show each frame when the audio clock reaches its timestamp
        Thread videoT = new Thread(() -> {
            try {
                while (true) {
                    Pkt p = videoQ.take();
                    if (p.data.length == 0) break;
                    if (audioOk && audioBase >= 0) {   // sync to the audio clock; without audio the server's pacing is enough
                        long waitMs = (p.ts - audioClockMicros(rate, ch)) / 1000;
                        if (waitMs < -100) continue;             // too late, drop frame
                        if (waitMs > 0) Thread.sleep(waitMs);
                    }
                    current = ImageIO.read(new ByteArrayInputStream(p.data));
                    panel.repaint();
                }
            } catch (Exception ignored) {}
        });
        videoT.setDaemon(true);
        videoT.start();

        // Network reader (main thread)
        try {
            while (true) {
                int type = in.readUnsignedByte();
                long ts = in.readLong();
                int len = in.readInt();
                byte[] data = new byte[len];
                in.readFully(data);
                if (type == 1) videoQ.put(new Pkt(ts, data));
                else if (audioOk) {
                    if (audioBase < 0) audioBase = ts;
                    audioQ.put(new Pkt(ts, data));
                }
            }
        } catch (EOFException e) {
            System.out.println("Stream finished.");
        } finally {
            videoQ.put(new Pkt(0, new byte[0]));
            audioQ.put(new Pkt(0, new byte[0]));
            socket.close();
        }
        audioT.join();
        videoT.join();
    }
}
