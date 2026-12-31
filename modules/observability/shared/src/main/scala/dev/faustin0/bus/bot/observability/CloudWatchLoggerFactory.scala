package dev.faustin0.bus.bot.observability

import cats.{ Applicative, MonadThrow }
import cats.effect.Clock
import org.typelevel.log4cats.{ LoggerFactory, SelfAwareStructuredLogger }

object CloudWatchLoggerFactory:

  def make[F[_]: {MonadThrow, Clock}](
    service: ServiceInfo,
    sink: LogSink[F],
    minLevel: LogLevel = LogLevel.Info
  ): LoggerFactory[F] = new LoggerFactory[F]:

    override def getLoggerFromName(name: String): SelfAwareStructuredLogger[F] =
      CloudWatchJsonLogger.make[F](
        service = service,
        sink = sink,
        minLevel = minLevel,
        loggerName = Option(name).map(_.trim).filter(_.nonEmpty)
      )

    override def fromName(name: String): F[SelfAwareStructuredLogger[F]] =
      Applicative[F].pure(getLoggerFromName(name))
