FROM sbtscala/scala-sbt:graalvm-community-21.0.2_1.12.11_2.13.18 AS builder

WORKDIR /code
COPY . /code
RUN sbt polling-bot/stage


FROM ghcr.io/graalvm/jdk-community:21
COPY --from=builder /code/modules/polling-bot/target/universal/stage/ /app
EXPOSE 80
ENTRYPOINT ["/app/bin/bus-info-bot"]
