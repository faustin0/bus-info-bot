FROM sbtscala/scala-sbt:eclipse-temurin-25_2.x AS builder

WORKDIR /code
COPY build.sbt ./
COPY project/ project/
RUN sbt polling-bot/update

COPY modules/polling-bot/ modules/polling-bot/
RUN sbt polling-bot/stage && mv target/out/jvm/scala-*/polling-bot/universal/stage /staged


FROM ghcr.io/graalvm/jdk-community:25
COPY --from=builder /staged /app
EXPOSE 80
ENTRYPOINT ["/app/bin/bus-info-bot"]
