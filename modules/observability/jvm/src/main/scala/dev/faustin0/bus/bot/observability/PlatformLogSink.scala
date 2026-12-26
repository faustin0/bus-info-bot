package dev.faustin0.bus.bot.observability

import cats.effect.Sync

object PlatformLogSink:

  def stdout[F[_]: Sync]: LogSink[F] = line =>
    val terminated = if line.endsWith("\n") then line else s"$line\n"
    Sync[F].delay(System.out.print(terminated))
