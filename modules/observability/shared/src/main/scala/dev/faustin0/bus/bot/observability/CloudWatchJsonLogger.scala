package dev.faustin0.bus.bot.observability

import cats.{ Applicative, Monad }
import cats.effect.Clock
import cats.syntax.all.*
import io.circe.Json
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
      level.priority >= minLevel.priority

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
          val line      = encodeEntry(
            timestamp = timestamp,
            level = level,
            message = evaluatedMsg,
            service = service,
            loggerName = loggerName,
            mergedCtx = baseCtx ++ ctx,
            cause = cause
          )
          sink.writeLine(line)
        }

    override def isTraceEnabled: F[Boolean] = Applicative[F].pure(isEnabled(LogLevel.Trace))
    override def isDebugEnabled: F[Boolean] = Applicative[F].pure(isEnabled(LogLevel.Debug))
    override def isInfoEnabled: F[Boolean]  = Applicative[F].pure(isEnabled(LogLevel.Info))
    override def isWarnEnabled: F[Boolean]  = Applicative[F].pure(isEnabled(LogLevel.Warn))
    override def isErrorEnabled: F[Boolean] = Applicative[F].pure(isEnabled(LogLevel.Error))

    override def trace(message: => String): F[Unit] =
      log(LogLevel.Trace, Map.empty, None, message)

    override def trace(t: Throwable)(message: => String): F[Unit] =
      log(LogLevel.Trace, Map.empty, Some(t), message)

    override def trace(ctx: Map[String, String])(msg: => String): F[Unit] =
      log(LogLevel.Trace, ctx, None, msg)

    override def trace(ctx: Map[String, String], t: Throwable)(msg: => String): F[Unit] =
      log(LogLevel.Trace, ctx, Some(t), msg)

    override def debug(message: => String): F[Unit] =
      log(LogLevel.Debug, Map.empty, None, message)

    override def debug(t: Throwable)(message: => String): F[Unit] =
      log(LogLevel.Debug, Map.empty, Some(t), message)

    override def debug(ctx: Map[String, String])(msg: => String): F[Unit] =
      log(LogLevel.Debug, ctx, None, msg)

    override def debug(ctx: Map[String, String], t: Throwable)(msg: => String): F[Unit] =
      log(LogLevel.Debug, ctx, Some(t), msg)

    override def info(message: => String): F[Unit] =
      log(LogLevel.Info, Map.empty, None, message)

    override def info(t: Throwable)(message: => String): F[Unit] =
      log(LogLevel.Info, Map.empty, Some(t), message)

    override def info(ctx: Map[String, String])(msg: => String): F[Unit] =
      log(LogLevel.Info, ctx, None, msg)

    override def info(ctx: Map[String, String], t: Throwable)(msg: => String): F[Unit] =
      log(LogLevel.Info, ctx, Some(t), msg)

    override def warn(message: => String): F[Unit] =
      log(LogLevel.Warn, Map.empty, None, message)

    override def warn(t: Throwable)(message: => String): F[Unit] =
      log(LogLevel.Warn, Map.empty, Some(t), message)

    override def warn(ctx: Map[String, String])(msg: => String): F[Unit] =
      log(LogLevel.Warn, ctx, None, msg)

    override def warn(ctx: Map[String, String], t: Throwable)(msg: => String): F[Unit] =
      log(LogLevel.Warn, ctx, Some(t), msg)

    override def error(message: => String): F[Unit] =
      log(LogLevel.Error, Map.empty, None, message)

    override def error(t: Throwable)(message: => String): F[Unit] =
      log(LogLevel.Error, Map.empty, Some(t), message)

    override def error(ctx: Map[String, String])(msg: => String): F[Unit] =
      log(LogLevel.Error, ctx, None, msg)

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
    val serviceJson = Json.fromFields(
      List("name" -> Json.fromString(service.name)) ++
        service.version.filter(_.nonEmpty).map("version" -> Json.fromString(_))
    )

    val loggerField = loggerName.filter(_.nonEmpty).map("logger" -> Json.fromString(_))

    val faasField = mergedCtx.get(InvocationIdKey).map { invId =>
      "faas" -> Json.obj("invocation_id" -> Json.fromString(invId))
    }

    val traceField = mergedCtx.get(TraceIdKey).map(TraceIdKey -> Json.fromString(_))
    val spanField  = mergedCtx.get(SpanIdKey).map(SpanIdKey -> Json.fromString(_))

    val residualAttrs = mergedCtx -- ExtractedKeys
    val attrsField    = Option.when(residualAttrs.nonEmpty)(
      "attributes" -> Json.fromFields(
        residualAttrs.toList.sortBy(_._1).map { case (k, v) => k -> Json.fromString(v) }
      )
    )

    val errorField = cause.map { e =>
      "error" -> Json.obj(
        "type"    -> Json.fromString(e.getClass.getName),
        "message" -> Json.fromString(Option(e.getMessage).getOrElse(e.toString))
      )
    }

    val fields: List[(String, Json)] =
      List(
        "timestamp" -> Json.fromString(timestamp),
        "level"     -> Json.fromString(level.wireName),
        "message"   -> Json.fromString(message)
      ) ++
        loggerField.toList ++
        List("service" -> serviceJson) ++
        faasField.toList ++
        traceField.toList ++
        spanField.toList ++
        attrsField.toList ++
        errorField.toList

    Json.fromFields(fields).noSpaces
