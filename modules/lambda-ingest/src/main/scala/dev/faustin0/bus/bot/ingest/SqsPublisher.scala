package dev.faustin0.bus.bot.ingest

trait SqsPublisher[F[_]]:
  def publish(msg: SqsMessage): F[Unit]
