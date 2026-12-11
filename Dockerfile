# ---- build stage: compile the server ----
FROM eclipse-temurin:17-jdk-jammy AS build
WORKDIR /src
COPY StreamServer.java .
RUN javac -d /out StreamServer.java

# ---- runtime stage: JRE + ffmpeg ----
FROM eclipse-temurin:17-jre-jammy
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /out /app
EXPOSE 5000
# args: <file> <port> <numClients>
ENTRYPOINT ["java", "-cp", "/app", "StreamServer"]
CMD ["/data/video.mp4", "5000", "2"]
