package dev.faustin0.bus.bot.observability

import java.io.{ PrintWriter, StringWriter }

import cats.{ Applicative, MonadThrow }
import cats.effect.Clock
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.typelevel.log4cats.SelfAwareStructuredLogger

/** log4cats `SelfAwareStructuredLogger` emitting one AWS Lambda / OpenTelemetry-style JSON object per line.
  *
  * Per-request context (trace / invocation correlation) is attached with log4cats' built-in `addContext` on the logger
  * or `LoggerFactory`; keys listed in [[CorrelationKeys]] are lifted into top-level fields.
  */
object CloudWatchJsonLogger:

  def make[F[_]: MonadThrow: Clock](
    service: ServiceInfo,
    sink: LogSink[F],
    minLevel: LogLevel = LogLevel.Info,
    loggerName: Option[String] = None
  ): SelfAwareStructuredLogger[F] =
    val normalizedLogger = loggerName.map(_.trim).filter(_.nonEmpty)

    new SelfAwareStructuredLogger[F]:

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
          // `msg` is forced inside the continuation so it is evaluated only when the effect runs (not while merely
          // building it), keeping logging referentially transparent and surfacing a throwing message inside F.
          Clock[F].realTime.flatMap { now =>
            val timestamp = PlatformTimestamp.formatIso(now.toMillis)
            sink
              .writeLine(encodeEntry(timestamp, level, msg, service, normalizedLogger, ctx, cause))
              .handleError(_ => ()) // Best-effort: don't fail the caller if the log sink fails. it should never happen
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
    val residualAttrs = mergedCtx -- CorrelationKeys.All
    val serviceJson   = Json
      .obj(
        "name"    -> service.name.asJson,
        "version" -> service.version.asJson
      )
      .dropNullValues

    val attributesJson = Option.when(residualAttrs.nonEmpty)(
      Json.fromFields(residualAttrs.toList.sortBy(_._1).map((k, v) => k -> v.asJson))
    )

    Json
      .obj(
        "timestamp"  -> timestamp.asJson,
        "level"      -> level.wireName.asJson,
        "message"    -> message.asJson,
        "logger"     -> loggerName.asJson,
        "service"    -> serviceJson,
        "faas"       -> mergedCtx
          .get(CorrelationKeys.InvocationId)
          .map(id => Json.obj("invocation_id" -> id.asJson))
          .asJson,
        "trace_id"   -> mergedCtx.get(CorrelationKeys.TraceId).asJson,
        "span_id"    -> mergedCtx.get(CorrelationKeys.SpanId).asJson,
        "attributes" -> attributesJson.asJson,
        "error"      -> cause.map(encodeError).asJson
      )
      .dropNullValues
      .noSpaces

  private def encodeError(e: Throwable): Json =
    val stackTrace   = formatStackTrace(e)
    val causeSummary = Option(e.getCause).map(formatThrowableHeader)
    Json
      .obj(
        "type"        -> e.getClass.getName.asJson,
        "message"     -> Option(e.getMessage).getOrElse(e.toString).asJson,
        "stack_trace" -> stackTrace.asJson,
        "cause"       -> causeSummary.asJson
      )
      .dropNullValues

  private def formatThrowableHeader(t: Throwable): String =
    val className = t.getClass.getName
    Option(t.getMessage).map(_.trim).filter(_.nonEmpty).fold(className)(msg => s"$className: $msg")

  private def formatStackTrace(e: Throwable): Option[String] =
    Option
      .when(hasStackFrames(e)) {
        val sw = new StringWriter()
        e.printStackTrace(new PrintWriter(sw))
        sw.toString.trim
      }
      .filter(_.nonEmpty)

  private def hasStackFrames(root: Throwable): Boolean =
    val visited = scala.collection.mutable.ArrayBuffer.empty[Throwable]

    def loop(t: Throwable): Boolean =
      if visited.exists(_ eq t) then false
      else
        visited += t
        Option(t.getStackTrace).exists(_.nonEmpty) ||
        Option(t.getSuppressed).exists(_.exists(loop)) ||
        Option(t.getCause).exists(loop)

    loop(root)
