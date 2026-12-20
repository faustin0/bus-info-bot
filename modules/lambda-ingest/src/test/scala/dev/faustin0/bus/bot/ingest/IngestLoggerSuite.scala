package dev.faustin0.bus.bot.ingest

import scala.concurrent.duration.*

import cats.Applicative
import cats.effect.{ Clock, IO, Ref }
import io.circe.Json
import io.circe.parser.parse
import munit.CatsEffectSuite

class IngestLoggerSuite extends CatsEffectSuite:

  private val clockOffset       = 1.hour + 2.minutes + 3.seconds + 456.millis
  private val expectedTimestamp = "1970-01-01T01:02:03.456Z"

  // Custom Clock[IO] avoids pulling in cats-effect-testkit (TestControl) just for deterministic timestamps.
  private given Clock[IO] = new Clock[IO]:
    override def applicative: Applicative[IO]  = Applicative[IO]
    override def monotonic: IO[FiniteDuration] = IO.pure(Duration.Zero)
    override def realTime: IO[FiniteDuration]  = IO.pure(clockOffset)

  test("resolveAppVersion falls back to dev when APP_VERSION is missing or blank") {
    assertEquals(IngestLogger.resolveAppVersion(None), "dev")
    assertEquals(IngestLogger.resolveAppVersion(Some("")), "dev")
    assertEquals(IngestLogger.resolveAppVersion(Some("   ")), "dev")
  }

  test("resolveAppVersion trims and preserves non-empty APP_VERSION") {
    assertEquals(IngestLogger.resolveAppVersion(Some("v0.2.1")), "v0.2.1")
    assertEquals(IngestLogger.resolveAppVersion(Some("  pr-42  ")), "pr-42")
  }

  test("json logger emits single-line OTel JSON with service.version on warn") {
    for
      lines  <- Ref.of[IO, List[String]](Nil)
      logger  = IngestLogger.json[IO](
                  appVersion = "v1.2.3",
                  emitLine = line => lines.update(_ :+ line)
                )
      _      <- logger.warn("Ignoring invalid payload")
      logged <- lines.get
    yield
      assertEquals(logged.size, 1)
      val raw = logged.head
      assert(!raw.contains("\n"))
      assertEquals(
        parse(raw),
        Right(
          Json.obj(
            "timestamp"       -> Json.fromString(expectedTimestamp),
            "severity_text"   -> Json.fromString("WARN"),
            "severity_number" -> Json.fromInt(13),
            "body"            -> Json.fromString("Ignoring invalid payload"),
            "service.name"    -> Json.fromString("lambda-ingest"),
            "service.version" -> Json.fromString("v1.2.3")
          )
        )
      )
  }

  test("json logger emits single-line OTel JSON with service.version and exception.* attributes on error") {
    val boom = new IllegalStateException("SQS unavailable")
    for
      lines  <- Ref.of[IO, List[String]](Nil)
      logger  = IngestLogger.json[IO](
                  appVersion = "v1.2.3",
                  emitLine = line => lines.update(_ :+ line)
                )
      _      <- logger.error("Failed to publish update", boom)
      logged <- lines.get
    yield
      assertEquals(logged.size, 1)
      val raw = logged.head
      assert(!raw.contains("\n"))
      parse(raw).toOption.flatMap(_.asObject) match
        case None      => fail(s"Expected JSON object, got: $raw")
        case Some(obj) =>
          val trace = obj("exception.stacktrace").flatMap(_.asString)
          assert(trace.exists(_.contains("IllegalStateException")))
          assertEquals(
            Json.fromJsonObject(obj.remove("exception.stacktrace")),
            Json.obj(
              "timestamp"         -> Json.fromString(expectedTimestamp),
              "severity_text"     -> Json.fromString("ERROR"),
              "severity_number"   -> Json.fromInt(17),
              "body"              -> Json.fromString("Failed to publish update"),
              "service.name"      -> Json.fromString("lambda-ingest"),
              "service.version"   -> Json.fromString("v1.2.3"),
              "exception.type"    -> Json.fromString(boom.getClass.getName),
              "exception.message" -> Json.fromString("SQS unavailable")
            )
          )
  }

  test("json logger omits exception.message when Throwable message is null") {
    val nameless = new RuntimeException(null: String)
    for
      lines  <- Ref.of[IO, List[String]](Nil)
      logger  = IngestLogger.json[IO](
                  appVersion = "dev",
                  emitLine = line => lines.update(_ :+ line)
                )
      _      <- logger.error("Unexpected failure", nameless)
      logged <- lines.get
    yield
      assertEquals(logged.size, 1)
      val raw = logged.head
      assert(!raw.contains("\n"))
      parse(raw).toOption.flatMap(_.asObject) match
        case None      => fail(s"Expected JSON object, got: $raw")
        case Some(obj) =>
          assert(obj("exception.stacktrace").flatMap(_.asString).exists(_.nonEmpty))
          assertEquals(
            Json.fromJsonObject(obj.remove("exception.stacktrace")),
            Json.obj(
              "timestamp"       -> Json.fromString(expectedTimestamp),
              "severity_text"   -> Json.fromString("ERROR"),
              "severity_number" -> Json.fromInt(17),
              "body"            -> Json.fromString("Unexpected failure"),
              "service.name"    -> Json.fromString("lambda-ingest"),
              "service.version" -> Json.fromString("dev"),
              "exception.type"  -> Json.fromString(nameless.getClass.getName)
            )
          )
  }
