package dev.faustin0.bus.bot.ingest

import java.io.{ PrintWriter, StringWriter }

import scala.scalajs.js

import cats.{ Applicative, Monad }
import cats.effect.Clock
import cats.effect.std.Console
import cats.syntax.all.*
import io.circe.Json

trait IngestLogger[F[_]]:
  def warn(message: String): F[Unit]
  def error(message: String, cause: Throwable): F[Unit]

object IngestLogger:

  val DefaultAppVersion: String = "dev"
  private val ServiceName       = "lambda-ingest"

  // OpenTelemetry Logs Data Model severity numbers (https://opentelemetry.io/docs/specs/otel/logs/data-model/#field-severitynumber)
  private enum Severity(val text: String, val number: Int):
    case Warn  extends Severity("WARN", 13)
    case Error extends Severity("ERROR", 17)

  def resolveAppVersion(raw: Option[String]): String =
    raw.map(_.trim).filter(_.nonEmpty).getOrElse(DefaultAppVersion)

  def json[F[_]: Monad: Clock](
    appVersion: String,
    emitLine: String => F[Unit]
  ): IngestLogger[F] = new IngestLogger[F]:

    override def warn(message: String): F[Unit] =
      nowIso.flatMap { timestamp =>
        emitLine(encodeEntry(timestamp, Severity.Warn, appVersion, message, None))
      }

    override def error(message: String, cause: Throwable): F[Unit] =
      nowIso.flatMap { timestamp =>
        emitLine(encodeEntry(timestamp, Severity.Error, appVersion, message, Some(cause)))
      }

    // Scala.js javalib does not include java.time.Instant (so Clock[F].realTimeInstant is unavailable
    // without adding scala-java-time, which also increases the Lambda JS bundle size). Delegate ISO-8601
    // formatting of Clock[F].realTime directly to Node/V8's built-in Date.toISOString().
    private def nowIso: F[String] =
      Clock[F].realTime.map(d => new js.Date(d.toMillis.toDouble).toISOString())

  def console[F[_]: Monad: Console: Clock](appVersion: Option[String]): IngestLogger[F] =
    json[F](
      appVersion = IngestLogger.resolveAppVersion(appVersion),
      emitLine = Console[F].println
    )

  def noop[F[_]: Applicative]: IngestLogger[F] = new IngestLogger[F]:
    override def warn(message: String): F[Unit]                    = ().pure[F]
    override def error(message: String, cause: Throwable): F[Unit] = ().pure[F]

  // Follows OpenTelemetry Logs Data Model & Semantic Conventions (service.*, exception.*).
  private def encodeEntry(
    timestamp: String,
    severity: Severity,
    appVersion: String,
    body: String,
    cause: Option[Throwable]
  ): String =
    val baseFields      = List(
      "timestamp"       -> Json.fromString(timestamp),
      "severity_text"   -> Json.fromString(severity.text),
      "severity_number" -> Json.fromInt(severity.number),
      "body"            -> Json.fromString(body),
      "service.name"    -> Json.fromString(ServiceName),
      "service.version" -> Json.fromString(appVersion)
    )
    val exceptionFields = cause.toList.flatMap { err =>
      val messageField    =
        Option(err.getMessage).map(_.trim).filter(_.nonEmpty).map("exception.message" -> Json.fromString(_))
      val stacktraceField = stackTraceOf(err).map("exception.stacktrace" -> Json.fromString(_))
      List("exception.type" -> Json.fromString(err.getClass.getName)) ++ messageField ++ stacktraceField
    }
    Json.fromFields(baseFields ++ exceptionFields).noSpaces

  private def stackTraceOf(err: Throwable): Option[String] =
    val sw = new StringWriter()
    err.printStackTrace(new PrintWriter(sw))
    Option(sw.toString).map(_.trim).filter(_.nonEmpty)
