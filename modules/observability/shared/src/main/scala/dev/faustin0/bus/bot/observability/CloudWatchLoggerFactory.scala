package dev.faustin0.bus.bot.observability

import cats.{ Applicative, Monad }
import cats.effect.Clock
import org.typelevel.log4cats.{ LoggerFactory, SelfAwareStructuredLogger }

object CloudWatchLoggerFactory:

  def make[F[_]: Monad: Clock](
    service: ServiceInfo,
    sink: LogSink[F],
    minLevel: LogLevel = LogLevel.Info,
    baseCtx: Map[String, String] = Map.empty
  ): LoggerFactory[F] = new LoggerFactory[F]:

    override def getLoggerFromName(name: String): SelfAwareStructuredLogger[F] =
      CloudWatchJsonLogger.make[F](
        service = service,
        sink = sink,
        minLevel = minLevel,
        loggerName = Option(name).filter(_.nonEmpty),
        baseCtx = baseCtx
      )

    override def fromName(name: String): F[SelfAwareStructuredLogger[F]] =
      Applicative[F].pure(getLoggerFromName(name))
