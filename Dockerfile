ARG GRAALVM_IMAGE=container-registry.oracle.com/graalvm/native-image:25
FROM ${GRAALVM_IMAGE} AS build
WORKDIR /workspace
ENV LANG=C.UTF-8
ENV LC_ALL=C.UTF-8

COPY gradlew settings.gradle build.gradle ./
COPY gradle gradle/
RUN ./gradlew dependencies --no-daemon -q

COPY src src/
RUN ./gradlew nativeCompile --no-daemon -x test

FROM node:24-bookworm-slim AS yt-dlp-runtime

FROM ubuntu:noble AS runtime
WORKDIR /app

ENV LANG=C.UTF-8
ENV LC_ALL=C.UTF-8

# upgrade pulls security fixes newer than the base image
RUN apt-get update && apt-get upgrade -y --no-install-recommends \
    && apt-get install -y --no-install-recommends \
        ffmpeg \
        ca-certificates \
        libstdc++6 \
        zlib1g \
        python3 \
        python3-venv \
    && rm -rf /var/lib/apt/lists/*

COPY --from=yt-dlp-runtime /usr/local/bin/node /usr/local/bin/node
RUN python3 -m venv /opt/yt-dlp \
    && /opt/yt-dlp/bin/pip install --no-cache-dir \
        "yt-dlp[curl-cffi]==2026.11.23" \
        yt-dlp-ejs==0.8.0 \
        bgutil-ytdlp-pot-provider==2.0.2

RUN groupadd -r app && useradd -r -g app -u 1001 app \
    && mkdir -p /tmp/discord-downloads \
    && chown -R app:app /tmp/discord-downloads

COPY --from=build --chown=app:app /workspace/build/native/nativeCompile/discord-downloader-bot ./discord-downloader-bot
COPY --chown=app:app entrypoint.sh entrypoint.sh
RUN chmod +x ./entrypoint.sh ./discord-downloader-bot

USER app

ENV PATH="/opt/yt-dlp/bin:/usr/local/bin:/usr/bin:/bin"

EXPOSE 8080

ENTRYPOINT ["./entrypoint.sh"]

