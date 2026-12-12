import javax.swing.*;
import java.awt.*;
import java.awt.event.*;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Remote control window for StreamServer.  Usage: java ControlPanel [host=localhost] [controlPort=5001] */
public class ControlPanel {
    static String host = "localhost";
    static int port = 5001;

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
    static volatile String curState = "WAITING";
    static boolean dragging, updatingLoop;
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

        for (JComponent c : controls) c.setEnabled(!st.equals("WAITING"));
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

        JPanel left = new JPanel(new BorderLayout(4, 4));
        left.add(top, BorderLayout.NORTH);
        left.add(seek, BorderLayout.CENTER);
        left.add(buttons, BorderLayout.SOUTH);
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
        JPanel sideBtns = new JPanel(new GridLayout(1, 2, 4, 4));
        sideBtns.add(reload);
        sideBtns.add(quit);
        side.add(sideBtns, BorderLayout.SOUTH);
        side.setPreferredSize(new Dimension(260, 200));
        side.setBorder(BorderFactory.createEmptyBorder(10, 4, 4, 10));

        status.setBorder(BorderFactory.createEmptyBorder(4, 10, 6, 10));

        fr.add(left, BorderLayout.CENTER);
        fr.add(side, BorderLayout.EAST);
        fr.add(status, BorderLayout.SOUTH);
        fr.setSize(820, 300);
        fr.setLocationRelativeTo(null);
        fr.setVisible(true);
        for (JComponent c : controls) c.setEnabled(false);
    }

    public static void main(String[] args) {
        if (args.length > 0) host = args[0];
        if (args.length > 1) port = Integer.parseInt(args[1]);
        SwingUtilities.invokeLater(ControlPanel::build);
        io.scheduleWithFixedDelay(ControlPanel::poll, 0, 500, TimeUnit.MILLISECONDS);
    }
}
