package dev.faustin0.bus.bot.observability

import cats.Applicative

trait LogSink[F[_]]:
  def writeLine(line: String): F[Unit]

object LogSink:
  def noop[F[_]: Applicative]: LogSink[F] = _ => Applicative[F].unit
