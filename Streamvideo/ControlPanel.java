import javax.swing.*;
import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import javax.swing.filechooser.FileNameExtensionFilter;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Remote control window for StreamServer.  Usage: java ControlPanel [host=localhost] [controlPort=5001] */
public class ControlPanel {
    static String host = "localhost";
    static int port = 5001;          // control port
    static int streamPort = 5000;    // video port (for the preview)

    // ---- network (only used from the single "io" thread) ----
    static Socket sock;
    static BufferedReader rd;
    static PrintWriter wr;
    static final ScheduledExecutorService io = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r);
        t.setDaemon(true);
        return t;
    });

    static void connect() throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), 1500);
        s.setSoTimeout(3000);
        sock = s;
        rd = new BufferedReader(new InputStreamReader(s.getInputStream()));
        wr = new PrintWriter(new OutputStreamWriter(s.getOutputStream()), true);
    }

    static void close() {
        try { if (sock != null) sock.close(); } catch (IOException ignored) {}
        sock = null;
    }

    static String send(String cmd) throws IOException {
        if (sock == null) connect();
        try {
            wr.println(cmd);
            String r = rd.readLine();
            if (r == null) throw new IOException("closed");
            return r;
        } catch (IOException e) {
            close();
            throw e;
        }
    }

    // ---- UI ----
    static final JLabel title = new JLabel("Connecting...", SwingConstants.CENTER);
    static final JLabel timeLbl = new JLabel("--:-- / --:--", SwingConstants.CENTER);
    static final JLabel status = new JLabel(" ");
    static final JSlider seek = new JSlider(0, 100, 0);
    static final JButton playPause = new JButton("Play");
    static final JCheckBox loopBox = new JCheckBox("Loop playlist");
    static final DefaultListModel<String> model = new DefaultListModel<>();
    static final JList<String> list = new JList<>(model);
    static final java.util.List<JComponent> controls = new java.util.ArrayList<>();
    static final JButton uploadBtn = new JButton("Upload video...");
    static final JProgressBar progress = new JProgressBar(0, 100);
    static volatile boolean uploading;
    static volatile BufferedImage frame;
    static final JPanel videoPanel = new JPanel() {
        @Override protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            g.setColor(Color.BLACK);
            g.fillRect(0, 0, getWidth(), getHeight());
            BufferedImage img = frame;
            if (img == null) { g.setColor(Color.GRAY); g.drawString("Waiting for video...", 12, 20); return; }
            double sc = Math.min((double) getWidth() / img.getWidth(), (double) getHeight() / img.getHeight());
            int w = (int) (img.getWidth() * sc), h = (int) (img.getHeight() * sc);
            g.drawImage(img, (getWidth() - w) / 2, (getHeight() - h) / 2, w, h, null);
        }
    };
    static volatile String curState = "WAITING";
    static boolean dragging, updatingLoop;
    static JButton quitRef;
    static String lastNames = "";

    static String fmt(double s) {
        int t = (int) Math.max(0, s);
        return String.format("%02d:%02d", t / 60, t % 60);
    }

    static void cmd(String c) {
        io.execute(() -> {
            try {
                String r = send(c);
                if (r.startsWith("ERR")) SwingUtilities.invokeLater(() -> status.setText(r));
            } catch (IOException ignored) {}
            poll();
        });
    }

    static JButton button(String text, String command) {
        JButton b = new JButton(text);
        b.addActionListener(e -> cmd(command));
        controls.add(b);
        return b;
    }

    static void poll() {
        try {
            String r = send("state");
            String[] f = r.split("\t", -1);
            if (f.length >= 9 && f[0].equals("STATE")) SwingUtilities.invokeLater(() -> apply(f));
        } catch (IOException e) {
            SwingUtilities.invokeLater(() -> {
                status.setText("Not connected to " + host + ":" + port + " - retrying...");
                title.setText("Disconnected");
                for (JComponent c : controls) c.setEnabled(false);
                uploadBtn.setEnabled(false);
            });
        }
    }

    static void apply(String[] f) {
        String st = f[1];
        int idx = Integer.parseInt(f[2]);
        double pos = Double.parseDouble(f[3]), dur = Double.parseDouble(f[4]);
        boolean loop = f[5].equals("1");
        String conn = f[6], need = f[7], names = f[8];
        curState = st;

        for (JComponent c : controls) c.setEnabled(!st.equals("WAITING") && !(model.isEmpty() && c != quitRef));
        uploadBtn.setEnabled(!uploading);
        playPause.setText(st.equals("PLAYING") ? "Pause" : st.equals("FINISHED") ? "Replay" : "Play");

        if (!names.equals(lastNames)) {
            lastNames = names;
            model.clear();
            if (!names.isEmpty()) {
                int i = 1;
                for (String n : names.split("\\|")) model.addElement((i++) + ". " + n);
            }
        }
        if (idx >= 1 && idx <= model.size()) {
            list.setSelectedIndex(idx - 1);
            list.ensureIndexIsVisible(idx - 1);
            String name = model.get(idx - 1);
            title.setText(st.equals("WAITING") ? "Waiting for players..." : name + "   [" + st + "]");
        }
        if (model.isEmpty() && !st.equals("WAITING")) title.setText("No videos yet - click 'Upload video...'");
        if (st.equals("WAITING")) title.setText("Waiting for players (" + conn + "/" + need + ")...");

        timeLbl.setText(fmt(pos) + " / " + (dur > 0 ? fmt(dur) : "--:--"));
        seek.setEnabled(dur > 0 && !st.equals("WAITING"));
        if (dur > 0 && !dragging) {
            seek.setMaximum((int) dur);
            seek.setValue((int) Math.min(pos, dur));
        }
        updatingLoop = true;
        loopBox.setSelected(loop);
        updatingLoop = false;
        status.setText("Connected to " + host + ":" + port + "   |   Players connected: " + conn + "/" + need);
    }

    static void build() {
        try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); } catch (Exception ignored) {}
        JFrame fr = new JFrame("Stream Server Control");
        fr.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);

        title.setFont(title.getFont().deriveFont(Font.BOLD, 16f));
        timeLbl.setFont(timeLbl.getFont().deriveFont(14f));

        // seek slider: drag, then release to jump
        seek.addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) { dragging = true; }
            @Override public void mouseReleased(MouseEvent e) {
                dragging = false;
                cmd("seek " + seek.getValue());
            }
        });
        controls.add(seek);

        playPause.addActionListener(e -> {
            String s = curState;
            cmd(s.equals("PLAYING") ? "pause" : s.equals("FINISHED") ? "restart" : "play");
        });
        controls.add(playPause);
        loopBox.addActionListener(e -> { if (!updatingLoop) cmd("loop"); });
        controls.add(loopBox);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.CENTER, 6, 6));
        buttons.add(button("|< Prev", "prev"));
        buttons.add(button("<< 10s", "seek -10"));
        buttons.add(playPause);
        buttons.add(button("10s >>", "seek +10"));
        buttons.add(button("Next >|", "next"));
        buttons.add(button("Restart", "restart"));
        buttons.add(loopBox);

        JPanel top = new JPanel(new GridLayout(2, 1));
        top.add(title);
        top.add(timeLbl);

        videoPanel.setPreferredSize(new Dimension(480, 270));
        JPanel bottom = new JPanel(new BorderLayout(4, 4));
        bottom.add(seek, BorderLayout.NORTH);
        bottom.add(buttons, BorderLayout.CENTER);
        JPanel left = new JPanel(new BorderLayout(4, 4));
        left.add(top, BorderLayout.NORTH);
        left.add(videoPanel, BorderLayout.CENTER);
        left.add(bottom, BorderLayout.SOUTH);
        left.setBorder(BorderFactory.createEmptyBorder(10, 10, 4, 10));

        // playlist: double-click to play
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2) {
                    int i = list.locationToIndex(e.getPoint());
                    if (i >= 0) cmd("play " + (i + 1));
                }
            }
        });
        JButton reload = button("Reload folder", "reload");
        JButton quit = new JButton("Stop server");
        quit.addActionListener(e -> {
            if (JOptionPane.showConfirmDialog(fr, "Stop the server and disconnect all players?",
                    "Stop server", JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION) cmd("quit");
        });
        controls.add(quit);
        JPanel side = new JPanel(new BorderLayout(4, 4));
        side.add(new JLabel("Playlist (double-click to play)"), BorderLayout.NORTH);
        side.add(new JScrollPane(list), BorderLayout.CENTER);
        quitRef = quit;
        uploadBtn.addActionListener(e -> chooseAndUpload(fr));
        JPanel sideBtns = new JPanel(new GridLayout(1, 3, 4, 4));
        sideBtns.add(uploadBtn);
        sideBtns.add(reload);
        sideBtns.add(quit);
        side.add(sideBtns, BorderLayout.SOUTH);
        side.setPreferredSize(new Dimension(380, 200));
        side.setBorder(BorderFactory.createEmptyBorder(10, 4, 4, 10));

        status.setBorder(BorderFactory.createEmptyBorder(4, 10, 6, 10));

        fr.add(left, BorderLayout.CENTER);
        fr.add(side, BorderLayout.EAST);
        progress.setStringPainted(true);
        progress.setVisible(false);
        JPanel south = new JPanel(new BorderLayout(8, 0));
        south.add(status, BorderLayout.CENTER);
        south.add(progress, BorderLayout.EAST);
        fr.add(south, BorderLayout.SOUTH);
        fr.setSize(1020, 640);
        fr.setLocationRelativeTo(null);
        fr.setVisible(true);
        for (JComponent c : controls) c.setEnabled(false);
        uploadBtn.setEnabled(false);
    }

    static void chooseAndUpload(JFrame fr) {
        JFileChooser fc = new JFileChooser();
        File hostHome = new File("/host-home");   // set by docker-compose when running in a container
        if (hostHome.isDirectory()) fc.setCurrentDirectory(hostHome);
        fc.setFileFilter(new FileNameExtensionFilter("Video files", "mp4", "m4v", "mkv", "mov", "avi", "webm"));
        fc.setMultiSelectionEnabled(true);
        if (fc.showOpenDialog(fr) != JFileChooser.APPROVE_OPTION) return;
        File[] files = fc.getSelectedFiles();
        uploading = true;
        uploadBtn.setEnabled(false);
        progress.setValue(0);
        progress.setVisible(true);
        new Thread(() -> {
            String last = "";
            for (int k = 0; k < files.length; k++) {
                final String label = files[k].getName() + (files.length > 1 ? "  (" + (k + 1) + "/" + files.length + ")" : "");
                SwingUtilities.invokeLater(() -> { progress.setValue(0); status.setText("Uploading " + label + " ..."); });
                last = upload(files[k]);
                if (last.startsWith("ERR")) break;
            }
            final String result = last;
            SwingUtilities.invokeLater(() -> {
                uploading = false;
                progress.setVisible(false);
                uploadBtn.setEnabled(true);
                status.setText(result.startsWith("OK")
                        ? "Upload complete. Double-click the video in the playlist to play it."
                        : "Upload failed: " + result);
            });
            poll();
        }, "uploader").start();
    }

    /** Sends one file over its own connection (so status polling keeps working). Returns the server reply. */
    static String upload(File f) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), 3000);
            OutputStream out = new BufferedOutputStream(s.getOutputStream(), 1 << 16);
            long size = f.length();
            out.write(("upload " + size + " " + f.getName() + "\n").getBytes(StandardCharsets.UTF_8));
            try (InputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[1 << 16];
                long sent = 0;
                int n, lastPct = -1;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    sent += n;
                    int pct = (int) (sent * 100 / size);
                    if (pct != lastPct) {
                        lastPct = pct;
                        final int v = pct;
                        SwingUtilities.invokeLater(() -> progress.setValue(v));
                    }
                }
            }
            out.flush();
            s.setSoTimeout(60000);
            String r = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8)).readLine();
            return r == null ? "ERR no reply" : r;
        } catch (IOException e) {
            return "ERR " + e.getMessage();
        }
    }

    /** Connects to the video port as a "preview" (video only, not counted as a player) and shows the frames. */
    static void previewLoop() {
        while (true) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(host, streamPort), 2000);
                OutputStream o = s.getOutputStream();
                o.write('P');
                o.flush();
                DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 16));
                in.readInt(); in.readInt(); in.readInt(); in.readInt();   // width, height, sampleRate, channels
                while (true) {
                    int type = in.readUnsignedByte();
                    in.readLong();                                         // timestamp (not needed here)
                    int len = in.readInt();
                    byte[] d = new byte[len];
                    in.readFully(d);
                    if (type == 1) {
                        BufferedImage img = ImageIO.read(new ByteArrayInputStream(d));
                        if (img != null) { frame = img; videoPanel.repaint(); }
                    }
                }
            } catch (IOException e) {
                // server not ready or connection closed: retry below
            }
            try { Thread.sleep(2000); } catch (InterruptedException e) { return; }
        }
    }

    public static void main(String[] args) {
        if (args.length > 0) host = args[0];
        if (args.length > 1) port = Integer.parseInt(args[1]);
        if (args.length > 2) streamPort = Integer.parseInt(args[2]);
        Thread pv = new Thread(ControlPanel::previewLoop, "preview");
        pv.setDaemon(true);
        pv.start();
        SwingUtilities.invokeLater(ControlPanel::build);
        io.scheduleWithFixedDelay(ControlPanel::poll, 0, 500, TimeUnit.MILLISECONDS);
    }
}
