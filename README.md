# TCP video streaming - plain JDK + Docker

## Windows - Option A (simplest, most reliable): server in Docker, clients on Windows
    docker compose up --build stream-server        (video.mp4 in this folder)
    javac PlayerClient.java                        (needs JDK 17+ on Windows)
    java PlayerClient localhost 5000               (run in two PowerShell windows)

## Windows - Option B: everything in Docker (WSL2 backend + WSLg)
    docker compose -f docker-compose.windows.yml up --build

## Linux: see docker-compose.yml (X11 + PulseAudio), run `xhost +local:docker` first.
