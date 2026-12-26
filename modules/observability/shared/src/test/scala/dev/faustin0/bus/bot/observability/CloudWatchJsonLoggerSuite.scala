package dev.faustin0.bus.bot.observability

import scala.concurrent.duration.*

import cats.Applicative
import cats.effect.{ Clock, IO, Ref }
import io.circe.Json
import io.circe.parser.parse
import munit.CatsEffectSuite
import org.typelevel.log4cats.LoggerFactory

class CloudWatchJsonLoggerSuite extends CatsEffectSuite:

  private val fixedRealTime     = 1.hour + 2.minutes + 3.seconds + 456.millis
  private val expectedTimestamp = "1970-01-01T01:02:03.456Z"

  // Lightweight deterministic Clock[IO] avoids pulling in cats-effect-testkit just for fixed timestamps.
  private given fixedClock: Clock[IO] = new Clock[IO]:
    override def applicative: Applicative[IO]  = Applicative[IO]
    override def monotonic: IO[FiniteDuration] = IO.pure(Duration.Zero)
    override def realTime: IO[FiniteDuration]  = IO.pure(fixedRealTime)

  private def recordingSink(ref: Ref[IO, Vector[String]]): LogSink[IO] =
    line => ref.update(_ :+ line)

  test("LogLevel.fromString parses standard names and aliases case-insensitively") {
    assertEquals(LogLevel.fromString("trace"), Some(LogLevel.Trace))
    assertEquals(LogLevel.fromString(" DEBUG "), Some(LogLevel.Debug))
    assertEquals(LogLevel.fromString("INFO"), Some(LogLevel.Info))
    assertEquals(LogLevel.fromString("warn"), Some(LogLevel.Warn))
    assertEquals(LogLevel.fromString("WARNING"), Some(LogLevel.Warn))
    assertEquals(LogLevel.fromString("error"), Some(LogLevel.Error))
    assertEquals(LogLevel.fromString("FATAL"), Some(LogLevel.Error))
    assertEquals(LogLevel.fromString("off"), Some(LogLevel.Off))
    assertEquals(LogLevel.fromString("unknown"), None)
  }

  test("LogLevel.fromEnv falls back to default when missing or invalid") {
    assertEquals(LogLevel.fromEnv(None), LogLevel.Info)
    assertEquals(LogLevel.fromEnv(Some("invalid"), LogLevel.Warn), LogLevel.Warn)
    assertEquals(LogLevel.fromEnv(Some("DEBUG"), LogLevel.Warn), LogLevel.Debug)
  }

  test("emits structured JSON with timestamp, service, correlation fields, attributes, and error") {
    val boom = new IllegalStateException("SQS unavailable")
    for
      lines <- Ref.of[IO, Vector[String]](Vector.empty)
      logger = CloudWatchJsonLogger.make[IO](
                 service = ServiceInfo("lambda-ingest", Some("v1.2.3")),
                 sink = recordingSink(lines),
                 minLevel = LogLevel.Trace,
                 loggerName = Some("dev.faustin0.bus.bot.ingest.WebhookHandler"),
                 baseCtx = Map(
                   "invocation_id" -> "req-123",
                   "trace_id"      -> "4bf92f3577b34da6a3ce929d0e0e4736",
                   "span_id"       -> "00f067aa0ba902b7"
                 )
               )
      _     <- logger.error(Map("update_id" -> "42", "chat_id" -> "99"), boom)("Failed to publish update")
      out   <- lines.get
    yield
      assertEquals(out.size, 1)
      assert(!out.head.contains("\n"))
      assertEquals(
        parse(out.head),
        Right(
          Json.obj(
            "timestamp"  -> Json.fromString(expectedTimestamp),
            "level"      -> Json.fromString("ERROR"),
            "message"    -> Json.fromString("Failed to publish update"),
            "logger"     -> Json.fromString("dev.faustin0.bus.bot.ingest.WebhookHandler"),
            "service"    -> Json.obj(
              "name"    -> Json.fromString("lambda-ingest"),
              "version" -> Json.fromString("v1.2.3")
            ),
            "faas"       -> Json.obj("invocation_id" -> Json.fromString("req-123")),
            "trace_id"   -> Json.fromString("4bf92f3577b34da6a3ce929d0e0e4736"),
            "span_id"    -> Json.fromString("00f067aa0ba902b7"),
            "attributes" -> Json.obj(
              "chat_id"   -> Json.fromString("99"),
              "update_id" -> Json.fromString("42")
            ),
            "error"      -> Json.obj(
              "type"    -> Json.fromString(boom.getClass.getName),
              "message" -> Json.fromString("SQS unavailable")
            )
          )
        )
      )
  }

  test("omits optional fields (version, logger, faas, trace_id, span_id, attributes) when absent") {
    val nameless = new RuntimeException(null: String)
    for
      lines <- Ref.of[IO, Vector[String]](Vector.empty)
      logger = CloudWatchJsonLogger.make[IO](
                 service = ServiceInfo("lambda-ingest", None),
                 sink = recordingSink(lines),
                 minLevel = LogLevel.Info,
                 loggerName = Some("")
               )
      _     <- logger.info("Started")
      _     <- logger.error(nameless)("Unexpected error")
      out   <- lines.get
    yield
      assertEquals(out.size, 2)
      assertEquals(
        parse(out(0)),
        Right(
          Json.obj(
            "timestamp" -> Json.fromString(expectedTimestamp),
            "level"     -> Json.fromString("INFO"),
            "message"   -> Json.fromString("Started"),
            "service"   -> Json.obj("name" -> Json.fromString("lambda-ingest"))
          )
        )
      )
      assertEquals(
        parse(out(1)),
        Right(
          Json.obj(
            "timestamp" -> Json.fromString(expectedTimestamp),
            "level"     -> Json.fromString("ERROR"),
            "message"   -> Json.fromString("Unexpected error"),
            "service"   -> Json.obj("name" -> Json.fromString("lambda-ingest")),
            "error"     -> Json.obj(
              "type"    -> Json.fromString(nameless.getClass.getName),
              "message" -> Json.fromString(nameless.toString)
            )
          )
        )
      )
  }

  test("short-circuits below minLevel without evaluating by-name message, Clock, or sink") {
    val failingClock: Clock[IO] = new Clock[IO]:
      override def applicative: Applicative[IO]  = Applicative[IO]
      override def monotonic: IO[FiniteDuration] = IO.raiseError(new AssertionError("monotonic must not be called"))
      override def realTime: IO[FiniteDuration]  = IO.raiseError(new AssertionError("realTime must not be called"))

    for
      lines     <- Ref.of[IO, Vector[String]](Vector.empty)
      suppressed = CloudWatchJsonLogger.make[IO](
                     service = ServiceInfo("lambda-ingest"),
                     sink = recordingSink(lines),
                     minLevel = LogLevel.Warn
                   )(using cats.Monad[IO], failingClock)
      tEnabled  <- suppressed.isTraceEnabled
      dEnabled  <- suppressed.isDebugEnabled
      iEnabled  <- suppressed.isInfoEnabled
      wEnabled  <- suppressed.isWarnEnabled
      eEnabled  <- suppressed.isErrorEnabled
      _         <- suppressed.trace(sys.error("must not evaluate"): String)
      _         <- suppressed.debug(Map("a" -> "1"))(sys.error("must not evaluate"): String)
      _         <- suppressed.info(sys.error("must not evaluate"): String)
      _         <- suppressed.info(new RuntimeException("ignored"))(sys.error("must not evaluate"): String)
      afterSkip <- lines.get
      active     = CloudWatchJsonLogger.make[IO](
                     service = ServiceInfo("lambda-ingest"),
                     sink = recordingSink(lines),
                     minLevel = LogLevel.Warn
                   )
      _         <- active.warn("Threshold reached")
      _         <- active.error("Failure occurred")
      afterEmit <- lines.get
    yield
      assertEquals(tEnabled, false)
      assertEquals(dEnabled, false)
      assertEquals(iEnabled, false)
      assertEquals(wEnabled, true)
      assertEquals(eEnabled, true)
      assertEquals(afterSkip, Vector.empty)
      assertEquals(afterEmit.size, 2)
      assertEquals(parse(afterEmit(0)).flatMap(_.hcursor.get[String]("level")), Right("WARN"))
      assertEquals(parse(afterEmit(1)).flatMap(_.hcursor.get[String]("level")), Right("ERROR"))
  }

  test("CloudWatchLoggerFactory creates loggers and propagates logger name") {
    for
      lines                  <- Ref.of[IO, Vector[String]](Vector.empty)
      given LoggerFactory[IO] = CloudWatchLoggerFactory.make[IO](
                                  service = ServiceInfo("lambda-ingest", Some("1.0.0")),
                                  sink = recordingSink(lines),
                                  minLevel = LogLevel.Debug,
                                  baseCtx = Map("invocation_id" -> "inv-9")
                                )
      byName                  = LoggerFactory[IO].getLoggerFromName("custom.Logger")
      fromEffect             <- LoggerFactory[IO].fromName("effect.Logger")
      autoNamed               = LoggerFactory[IO].getLogger
      _                      <- byName.debug("from getLoggerFromName")
      _                      <- fromEffect.info("from fromName")
      _                      <- autoNamed.warn("from getLogger")
      out                    <- lines.get
    yield
      assertEquals(out.size, 3)
      assertEquals(parse(out(0)).flatMap(_.hcursor.get[String]("logger")), Right("custom.Logger"))
      assertEquals(parse(out(1)).flatMap(_.hcursor.get[String]("logger")), Right("effect.Logger"))
      assertEquals(
        parse(out(2)).flatMap(_.hcursor.get[String]("logger")),
        Right("dev.faustin0.bus.bot.observability.CloudWatchJsonLoggerSuite")
      )
      assertEquals(
        parse(out(0)).flatMap(_.hcursor.downField("faas").get[String]("invocation_id")),
        Right("inv-9")
      )
  }
