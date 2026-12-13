package dev.faustin0.bus.bot.ingest

import cats.Applicative
import cats.effect.std.Console
import cats.syntax.applicative.*

trait IngestLogger[F[_]]:
  def warn(message: String): F[Unit]
  def error(message: String, cause: Throwable): F[Unit]

object IngestLogger:

  def console[F[_]: Console]: IngestLogger[F] = new IngestLogger[F]:
    override def warn(message: String): F[Unit] =
      Console[F].errorln(s"[WARN] $message")

    override def error(message: String, cause: Throwable): F[Unit] =
      Console[F].errorln(s"[ERROR] $message: ${cause.getMessage}")

  def noop[F[_]: Applicative]: IngestLogger[F] = new IngestLogger[F]:
    override def warn(message: String): F[Unit]                    = ().pure[F]
    override def error(message: String, cause: Throwable): F[Unit] = ().pure[F]
