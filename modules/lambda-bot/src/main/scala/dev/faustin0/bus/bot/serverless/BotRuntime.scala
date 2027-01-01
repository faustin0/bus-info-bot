package dev.faustin0.bus.bot.serverless

import scala.concurrent.duration.FiniteDuration

import cats.MonadThrow
import cats.effect.{ Clock, Concurrent, Resource }
import cats.effect.std.{ Env, UUIDGen }
import cats.syntax.all.*
import dev.faustin0.bus.bot.observability.*
import org.http4s.client.Client
import org.typelevel.log4cats.LoggerFactory

object BotRuntime:

  type InvocationHandler[F[_]] = (SqsEvent, Option[String]) => F[SqsBatchResponse]

  def resource[F[_]: {Concurrent, Clock, Env, UUIDGen}](
    clientResource: Resource[F, Client[F]],
    logSink: LogSink[F]
  ): Resource[F, InvocationHandler[F]] =
    for
      botToken      <- Resource.eval(requireBotToken[F]("TELEGRAM_BOT_TOKEN"))
      rawLogLevel   <- Resource.eval(Env[F].get("AWS_LAMBDA_LOG_LEVEL"))
      rawVersion    <- Resource.eval(Env[F].get("APP_VERSION"))
      httpClient    <- clientResource
      serviceInfo    = ServiceInfo(Configs.ServiceName, rawVersion)
      minLevel       = LogLevel.fromEnv(rawLogLevel, default = LogLevel.Info)
      baseFactory    = CloudWatchLoggerFactory.make[F](serviceInfo, logSink, minLevel)
      metricsEmitter = CloudWatchEmfEmitter.make[F](logSink)
      telegram       = Http4sTelegramClient.make[F](httpClient, botToken)
    yield (event: SqsEvent, invocationId: Option[String]) =>
      val invocationCtx      = invocationId.fold(Map.empty[String, String])(CorrelationKeys.invocationContext)
      given LoggerFactory[F] = baseFactory.addContext(invocationCtx)
      new SqsUpdateHandler[F](telegram, metricsEmitter).handle(event)

  def recordUnhandledFailure[F[_]: {MonadThrow, Clock, Env}](
    logSink: LogSink[F],
    invocationId: Option[String],
    elapsed: FiniteDuration,
    err: Throwable
  ): F[Unit] =
    for
      rawVersion    <- Env[F].get("APP_VERSION").handleError(_ => None)
      invocationCtx  = invocationId.fold(Map.empty[String, String])(CorrelationKeys.invocationContext)
      fallbackLogger = CloudWatchLoggerFactory
                         .make[F](ServiceInfo(Configs.ServiceName, rawVersion), logSink, LogLevel.Error)
                         .addContext(invocationCtx)
                         .getLogger
      metricsEmitter = CloudWatchEmfEmitter.make[F](logSink)
      _             <- fallbackLogger.error(err)("Unhandled Lambda invocation failure")
      _             <- BotMetrics.emitOutcome(metricsEmitter, BotOutcome.Error, elapsed)
    yield ()

  private def requireBotToken[F[_]: {MonadThrow, Env}](name: String): F[BotToken] =
    Env[F]
      .get(name)
      .map(_.flatMap(BotToken.from))
      .flatMap(
        MonadThrow[F].fromOption(_, new IllegalStateException(s"Missing or invalid environment variable: $name"))
      )
