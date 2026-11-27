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

FROM ubuntu:noble AS runtime
WORKDIR /app

ENV LANG=C.UTF-8
ENV LC_ALL=C.UTF-8

RUN apt-get update && apt-get install -y --no-install-recommends \
        ffmpeg \
        ca-certificates \
        libstdc++6 \
        zlib1g \
    && rm -rf /var/lib/apt/lists/*

RUN groupadd -r app && useradd -r -g app -u 1001 app \
    && mkdir -p /tmp/discord-downloads \
    && chown -R app:app /tmp/discord-downloads

COPY --from=build --chown=app:app /workspace/build/native/nativeCompile/discord-downloader-bot ./discord-downloader-bot
COPY --chown=app:app entrypoint.sh entrypoint.sh
RUN chmod +x ./entrypoint.sh ./discord-downloader-bot

USER app

EXPOSE 8080

ENTRYPOINT ["./entrypoint.sh"]


