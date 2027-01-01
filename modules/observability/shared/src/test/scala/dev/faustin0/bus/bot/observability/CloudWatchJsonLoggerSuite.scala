package dev.faustin0.bus.bot.observability

import cats.effect.{ Clock, IO, Ref }
import io.circe.literal.*
import io.circe.parser.parse
import munit.CatsEffectSuite
import org.typelevel.log4cats.LoggerFactory

import scala.concurrent.duration.*
import scala.util.control.NoStackTrace

class CloudWatchJsonLoggerSuite extends CatsEffectSuite:
  import ObservabilityTestFixtures.*

  private val fixedRealTime     = 1.hour + 2.minutes + 3.seconds + 456.millis
  private val expectedTimestamp = "1970-01-01T01:02:03.456Z"

  private given Clock[IO] = fixedClock(fixedRealTime)

  final private class StacklessFailure(msg: String) extends RuntimeException(msg) with NoStackTrace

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

  test("emits structured JSON with timestamp, service, correlation fields via addContext, attributes, and error") {
    val boom     = new StacklessFailure("SQS unavailable")
    val traceCtx = TraceContext
      .of("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7")
      .getOrElse(fail("Expected valid TraceContext"))

    for
      lines <- Ref.of[IO, Vector[String]](Vector.empty)
      logger = CloudWatchJsonLogger
                 .make[IO](
                   service = ServiceInfo("lambda-ingest", Some("v1.2.3")),
                   sink = recordingSink(lines),
                   minLevel = LogLevel.Trace,
                   loggerName = Some("dev.faustin0.bus.bot.ingest.WebhookHandler")
                 )
                 .addContext(CorrelationKeys.invocationContext("req-123"))
                 .addContext(traceCtx.correlationContext)
      _     <- logger.error(Map("update_id" -> "42", "chat_id" -> "99"), boom)("Failed to publish update")
      out   <- lines.get
    yield
      assertEquals(out.size, 1)
      assert(!out.head.contains("\n"))
      val expected =
        json"""{
          "timestamp": $expectedTimestamp,
          "level": "ERROR",
          "message": "Failed to publish update",
          "logger": "dev.faustin0.bus.bot.ingest.WebhookHandler",
          "service": {
            "name": "lambda-ingest",
            "version": "v1.2.3"
          },
          "faas": {
            "invocation_id": "req-123"
          },
          "trace_id": "4bf92f3577b34da6a3ce929d0e0e4736",
          "span_id": "00f067aa0ba902b7",
          "attributes": {
            "chat_id": "99",
            "update_id": "42"
          },
          "error": {
            "type": ${boom.getClass.getName},
            "message": "SQS unavailable"
          }
        }"""
      assertEquals(parse(out.head), Right(expected))
  }

  test("includes error.stack_trace (with full cause chain frames) and error.cause when Throwable carries causes") {
    val deepCause = new IllegalArgumentException("bad queue arn")
    val midCause  = new RuntimeException("transport rejected", deepCause)
    val wrapper   = new IllegalStateException("SQS send rejected", midCause)
    for
      lines <- Ref.of[IO, Vector[String]](Vector.empty)
      logger = CloudWatchJsonLogger.make[IO](
                 service = ServiceInfo("lambda-ingest"),
                 sink = recordingSink(lines),
                 minLevel = LogLevel.Error
               )
      _     <- logger.error(wrapper)("Publish failure")
      out   <- lines.get
    yield
      val errorCursor = parse(out.head).fold(err => fail(err.toString), identity).hcursor.downField("error")
      assertEquals(errorCursor.get[String]("type"), Right(wrapper.getClass.getName))
      assertEquals(errorCursor.get[String]("message"), Right("SQS send rejected"))
      assertEquals(
        errorCursor.get[String]("cause"),
        Right(s"${midCause.getClass.getName}: transport rejected")
      )
      val stack       = errorCursor.get[String]("stack_trace").getOrElse(fail("Expected stack_trace field"))
      assert(stack.nonEmpty, "stack_trace must not be empty for standard Throwables")
      assert(stack.contains(s"Caused by: ${midCause.getClass.getName}: transport rejected"))
      assert(stack.contains(s"Caused by: ${deepCause.getClass.getName}: bad queue arn"))
      deepCause.getStackTrace.headOption.foreach { frame =>
        assert(stack.contains(frame.toString), s"Expected root cause stack frame '$frame' in:\n$stack")
      }
  }

  test("preserves cause stack_trace even when outer Throwable has NoStackTrace") {
    val rootCause = new IllegalArgumentException("root failure with stack")
    val wrapper   = new RuntimeException("outer without stack", rootCause) with NoStackTrace

    for
      lines <- Ref.of[IO, Vector[String]](Vector.empty)
      logger = CloudWatchJsonLogger.make[IO](
                 service = ServiceInfo("lambda-ingest"),
                 sink = recordingSink(lines),
                 minLevel = LogLevel.Error
               )
      _     <- logger.error(wrapper)("Wrapped failure")
      out   <- lines.get
    yield
      val wrappedStack = parse(out.head)
        .fold(err => fail(err.toString), identity)
        .hcursor
        .downField("error")
        .get[String]("stack_trace")
        .getOrElse(fail("Expected cause stack_trace even when outer has NoStackTrace"))
      assert(wrappedStack.contains(s"Caused by: ${rootCause.getClass.getName}: root failure with stack"))
      rootCause.getStackTrace.headOption.foreach(frame => assert(wrappedStack.contains(frame.toString)))
  }

  test("omits optional fields (blank version, blank logger, faas, trace_id, span_id, attributes) when absent") {
    val nameless = new RuntimeException(null: String) with NoStackTrace
    for
      lines <- Ref.of[IO, Vector[String]](Vector.empty)
      logger = CloudWatchJsonLogger.make[IO](
                 service = ServiceInfo("lambda-ingest", Some("   ")),
                 sink = recordingSink(lines),
                 minLevel = LogLevel.Info,
                 loggerName = Some("   ")
               )
      _     <- logger.info("Started")
      _     <- logger.error(nameless)("Unexpected error")
      out   <- lines.get
    yield
      assertEquals(out.size, 2)
      assertEquals(
        parse(out(0)),
        Right(
          json"""{
            "timestamp": $expectedTimestamp,
            "level": "INFO",
            "message": "Started",
            "service": { "name": "lambda-ingest" }
          }"""
        )
      )
      assertEquals(
        parse(out(1)),
        Right(
          json"""{
            "timestamp": $expectedTimestamp,
            "level": "ERROR",
            "message": "Unexpected error",
            "service": { "name": "lambda-ingest" },
            "error": {
              "type": ${nameless.getClass.getName},
              "message": ${nameless.toString}
            }
          }"""
        )
      )
  }

  test("formats exact-second timestamps with .000Z consistently across JVM and JS") {
    inline given Clock[IO] = fixedClock(1.hour + 2.minutes + 3.seconds)
    for
      lines <- Ref.of[IO, Vector[String]](Vector.empty)
      logger = CloudWatchJsonLogger.make[IO](
                 service = ServiceInfo("lambda-ingest"),
                 sink = recordingSink(lines),
                 minLevel = LogLevel.Info
               )
      _     <- logger.info("On exact second")
      out   <- lines.get
    yield assertEquals(
      parse(out.head).flatMap(_.hcursor.get[String]("timestamp")),
      Right("1970-01-01T01:02:03.000Z")
    )
  }

  test("defers by-name message evaluation until the returned effect actually runs") {
    var evaluated = false
    for
      lines   <- Ref.of[IO, Vector[String]](Vector.empty)
      logger   = CloudWatchJsonLogger.make[IO](
                   service = ServiceInfo("lambda-ingest"),
                   sink = recordingSink(lines),
                   minLevel = LogLevel.Info
                 )
      unrun    = logger.info {
                   evaluated = true
                   "lazy message"
                 }
      _       <- IO(assertEquals(evaluated, false))
      _       <- unrun
      _       <- IO(assertEquals(evaluated, true))
      throwing = logger.info((throw new IllegalStateException("message boom")): String)
      attempt <- throwing.attempt
    yield assert(attempt.isLeft, "Exception thrown while building message must be captured inside F")
  }

  test("short-circuits below minLevel without evaluating by-name message, Clock, or sink") {
    for
      lines     <- Ref.of[IO, Vector[String]](Vector.empty)
      suppressed = {
        given Clock[IO] = failingClock
        CloudWatchJsonLogger
          .make[IO](
            service = ServiceInfo("lambda-ingest"),
            sink = recordingSink(lines),
            minLevel = LogLevel.Warn
          )
          .addContext(CorrelationKeys.invocationContext("inv-suppressed"))
      }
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

  test("CloudWatchLoggerFactory creates loggers and composes with LoggerFactory.addContext") {
    for
      lines                  <- Ref.of[IO, Vector[String]](Vector.empty)
      given LoggerFactory[IO] = CloudWatchLoggerFactory
                                  .make[IO](
                                    service = ServiceInfo("lambda-ingest", Some("1.0.0")),
                                    sink = recordingSink(lines),
                                    minLevel = LogLevel.Debug
                                  )
                                  .addContext(CorrelationKeys.invocationContext("inv-9"))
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
