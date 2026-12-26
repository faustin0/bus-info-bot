package dev.faustin0.bus.bot.observability

import cats.{ Applicative, Monad }
import cats.effect.Clock
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.typelevel.log4cats.SelfAwareStructuredLogger

object CloudWatchJsonLogger:

  private val InvocationIdKey = "invocation_id"
  private val TraceIdKey      = "trace_id"
  private val SpanIdKey       = "span_id"
  private val ExtractedKeys   = Set(InvocationIdKey, TraceIdKey, SpanIdKey)

  def make[F[_]: Monad: Clock](
    service: ServiceInfo,
    sink: LogSink[F],
    minLevel: LogLevel = LogLevel.Info,
    loggerName: Option[String] = None,
    baseCtx: Map[String, String] = Map.empty
  ): SelfAwareStructuredLogger[F] = new SelfAwareStructuredLogger[F]:

    private def isEnabled(level: LogLevel): Boolean =
      level >= minLevel

    private def log(
      level: LogLevel,
      ctx: Map[String, String],
      cause: Option[Throwable],
      msg: => String
    ): F[Unit] =
      if !isEnabled(level) then Applicative[F].unit
      else
        val evaluatedMsg = msg
        Clock[F].realTime.flatMap { now =>
          val timestamp = PlatformTimestamp.formatIso(now.toMillis)
          val line      = encodeEntry(timestamp, level, evaluatedMsg, service, loggerName, baseCtx ++ ctx, cause)
          sink.writeLine(line)
        }

    override def isTraceEnabled: F[Boolean] = isEnabled(LogLevel.Trace).pure[F]
    override def isDebugEnabled: F[Boolean] = isEnabled(LogLevel.Debug).pure[F]
    override def isInfoEnabled: F[Boolean]  = isEnabled(LogLevel.Info).pure[F]
    override def isWarnEnabled: F[Boolean]  = isEnabled(LogLevel.Warn).pure[F]
    override def isErrorEnabled: F[Boolean] = isEnabled(LogLevel.Error).pure[F]

    override def trace(message: => String): F[Unit]                                     = log(LogLevel.Trace, Map.empty, None, message)
    override def trace(t: Throwable)(message: => String): F[Unit]                       = log(LogLevel.Trace, Map.empty, Some(t), message)
    override def trace(ctx: Map[String, String])(msg: => String): F[Unit]               = log(LogLevel.Trace, ctx, None, msg)
    override def trace(ctx: Map[String, String], t: Throwable)(msg: => String): F[Unit] =
      log(LogLevel.Trace, ctx, Some(t), msg)

    override def debug(message: => String): F[Unit]                                     = log(LogLevel.Debug, Map.empty, None, message)
    override def debug(t: Throwable)(message: => String): F[Unit]                       = log(LogLevel.Debug, Map.empty, Some(t), message)
    override def debug(ctx: Map[String, String])(msg: => String): F[Unit]               = log(LogLevel.Debug, ctx, None, msg)
    override def debug(ctx: Map[String, String], t: Throwable)(msg: => String): F[Unit] =
      log(LogLevel.Debug, ctx, Some(t), msg)

    override def info(message: => String): F[Unit]                                     = log(LogLevel.Info, Map.empty, None, message)
    override def info(t: Throwable)(message: => String): F[Unit]                       = log(LogLevel.Info, Map.empty, Some(t), message)
    override def info(ctx: Map[String, String])(msg: => String): F[Unit]               = log(LogLevel.Info, ctx, None, msg)
    override def info(ctx: Map[String, String], t: Throwable)(msg: => String): F[Unit] =
      log(LogLevel.Info, ctx, Some(t), msg)

    override def warn(message: => String): F[Unit]                                     = log(LogLevel.Warn, Map.empty, None, message)
    override def warn(t: Throwable)(message: => String): F[Unit]                       = log(LogLevel.Warn, Map.empty, Some(t), message)
    override def warn(ctx: Map[String, String])(msg: => String): F[Unit]               = log(LogLevel.Warn, ctx, None, msg)
    override def warn(ctx: Map[String, String], t: Throwable)(msg: => String): F[Unit] =
      log(LogLevel.Warn, ctx, Some(t), msg)

    override def error(message: => String): F[Unit]                                     = log(LogLevel.Error, Map.empty, None, message)
    override def error(t: Throwable)(message: => String): F[Unit]                       = log(LogLevel.Error, Map.empty, Some(t), message)
    override def error(ctx: Map[String, String])(msg: => String): F[Unit]               = log(LogLevel.Error, ctx, None, msg)
    override def error(ctx: Map[String, String], t: Throwable)(msg: => String): F[Unit] =
      log(LogLevel.Error, ctx, Some(t), msg)

  private def encodeEntry(
    timestamp: String,
    level: LogLevel,
    message: String,
    service: ServiceInfo,
    loggerName: Option[String],
    mergedCtx: Map[String, String],
    cause: Option[Throwable]
  ): String =
    val residualAttrs = mergedCtx -- ExtractedKeys
    val serviceJson   = Json
      .obj(
        "name"    -> service.name.asJson,
        "version" -> service.version.filter(_.nonEmpty).asJson
      )
      .dropNullValues

    val attributesJson = Option.when(residualAttrs.nonEmpty)(
      Json.fromFields(residualAttrs.toList.sortBy(_._1).map((k, v) => k -> v.asJson))
    )

    val errorJson = cause.map { e =>
      Json.obj(
        "type"    -> e.getClass.getName.asJson,
        "message" -> Option(e.getMessage).getOrElse(e.toString).asJson
      )
    }

    Json
      .obj(
        "timestamp"  -> timestamp.asJson,
        "level"      -> level.wireName.asJson,
        "message"    -> message.asJson,
        "logger"     -> loggerName.filter(_.nonEmpty).asJson,
        "service"    -> serviceJson,
        "faas"       -> mergedCtx.get(InvocationIdKey).map(id => Json.obj("invocation_id" -> id.asJson)).asJson,
        "trace_id"   -> mergedCtx.get(TraceIdKey).asJson,
        "span_id"    -> mergedCtx.get(SpanIdKey).asJson,
        "attributes" -> attributesJson.asJson,
        "error"      -> errorJson.asJson
      )
      .dropNullValues
      .noSpaces
