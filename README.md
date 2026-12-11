# TCP video streaming - plain JDK (17+), no Maven

Requires: JDK 17+, and the `ffmpeg` program on PATH (server only).

Compile:   javac *.java
Server:    java StreamServer video.mp4 5000 2
Client x2: java PlayerClient localhost 5000     (run in two terminals / machines)
