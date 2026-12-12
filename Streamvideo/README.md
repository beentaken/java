# TCP video streaming - plain JDK + Docker (folder playlist)

Easiest on Windows: double-click start.bat (starts the server in Docker, then opens the
Control Panel + 2 players). stop.bat shuts the server container down.
The Control Panel is NOT part of the Docker server; it is a normal window started on Windows.

Put all your videos in the media folder (media\01-a.mp4, media\02-b.mp4 ...).
The server plays every video in the folder in name order, then stops (or repeats with `loop`).

## Windows - Option A: server in Docker, players on Windows
    docker compose up -d --build stream-server
    javac PlayerClient.java
    java PlayerClient localhost 5000          (two PowerShell windows)
    docker compose attach stream-server       (server console)

## Windows - Option B: everything in Docker (WSL2 + WSLg)
    docker compose -f docker-compose.windows.yml up -d --build
  Opens: Control Panel + 2 player windows (service names: control, client1, client2).
  In the panel, "Upload video..." browses your Windows user folder (mounted as /host-home).
    docker compose -f docker-compose.windows.yml attach stream-server

Detach WITHOUT stopping the server: Ctrl+P then Ctrl+Q.
(If "attach" is unknown: docker attach streaming-plain-stream-server-1)

## Control panel window (runs on Windows, talks to the server on port 5001)
    javac ControlPanel.java
    java ControlPanel                 (or: java ControlPanel <server-ip> 5001)
Buttons: Prev / -10s / Play-Pause / +10s / Next / Restart, seek slider, loop,
playlist (double-click a video), Reload folder, Stop server.
Compose publishes 5001 on 127.0.0.1 only (this PC). To control from another PC, change
"127.0.0.1:5001:5001" to "5001:5001" - note that anyone on your network could then control the server.

## Video preview in the control panel
The Control Panel also shows the video (no sound, so it does not echo the players). It connects to the video
port (5000) as a "preview": it is not counted as a player, so playback still waits for your real players.
Usage: java ControlPanel [host] [controlPort=5001] [videoPort=5000]

## Upload videos from the control panel
Click "Upload video..." and choose one or more videos. They are saved into the server's media folder,
added to the playlist right away (double-click to play). Works while other videos are playing.
If the folder was empty, the first uploaded video starts playing automatically.

## The server keeps running
It only stops with "Stop server" (or `quit`). Players can disconnect and reconnect or join late at any time;
when the playlist finishes, use Replay / Restart / double-click a video.

## Server console commands (same commands, optional)
    list             show the playlist (> marks current)
    play 3           jump to video number 3
    next / prev      next / previous video
    pause / play     pause / resume
    restart          current video from the start
    seek 90          jump to 90 s in the current video;  seek +10 / seek -10 to skip
    loop             toggle repeating the whole playlist
    reload           rescan the folder after adding/removing videos
    status           current video, position, connected clients
    quit             stop

## Linux: docker-compose.yml (X11 + PulseAudio), run `xhost +local:docker` first.
