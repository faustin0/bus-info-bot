package dev.faustin0.bus.bot.observability

import scala.concurrent.duration.*

import cats.data.NonEmptyList
import cats.effect.{ Clock, IO, Ref }
import io.circe.literal.*
import io.circe.parser.parse
import munit.CatsEffectSuite

class CloudWatchEmfEmitterSuite extends CatsEffectSuite:
  import ObservabilityTestFixtures.*

  private val fixedEpochMillis = 1700000000123L
  private given Clock[IO]      = fixedClock(fixedEpochMillis.millis)

  test("emits valid CloudWatch EMF JSON with timestamp, dimensions, metrics, and high-cardinality properties") {
    val metric = EmfMetric(
      namespace = "BusInfoBot",
      dimensionSets = NonEmptyList.of(List("Service", "Outcome"), List("Service")),
      dimensions = Map("Service" -> "lambda-ingest", "Outcome" -> "accepted"),
      metrics = NonEmptyList.of(
        MetricDatum.count("WebhookRequests"),
        MetricDatum.milliseconds("SqsPublishLatencyMs", 14.5.millis)
      ),
      properties = Map(
        "trace_id"  -> "4bf92f3577b34da6a3ce929d0e0e4736",
        "span_id"   -> "00f067aa0ba902b7",
        "update_id" -> "901",
        "chat_id"   -> "555"
      )
    )

    for
      lines  <- Ref.of[IO, Vector[String]](Vector.empty)
      emitter = CloudWatchEmfEmitter.make[IO](recordingSink(lines))
      _      <- emitter.emit(metric)
      out    <- lines.get
    yield
      assertEquals(out.size, 1)
      val raw = out.head
      assert(!raw.contains("\n"))

      val parsed   = parse(raw)
      val expected =
        json"""{
          "_aws": {
            "Timestamp": $fixedEpochMillis,
            "CloudWatchMetrics": [
              {
                "Namespace": "BusInfoBot",
                "Dimensions": [["Service", "Outcome"], ["Service"]],
                "Metrics": [
                  { "Name": "WebhookRequests", "Unit": "Count" },
                  { "Name": "SqsPublishLatencyMs", "Unit": "Milliseconds" }
                ]
              }
            ]
          },
          "level": "INFO",
          "Outcome": "accepted",
          "Service": "lambda-ingest",
          "WebhookRequests": 1.0,
          "SqsPublishLatencyMs": 14.5,
          "chat_id": "555",
          "span_id": "00f067aa0ba902b7",
          "trace_id": "4bf92f3577b34da6a3ce929d0e0e4736",
          "update_id": "901"
        }"""

      assertEquals(parsed, Right(expected))

      val declaredDimensions = parsed
        .flatMap(
          _.hcursor
            .downField("_aws")
            .downField("CloudWatchMetrics")
            .downArray
            .get[List[List[String]]]("Dimensions")
        )
        .map(_.flatten.toSet)

      assertEquals(declaredDimensions, Right(Set("Service", "Outcome")))
      declaredDimensions.foreach { dims =>
        assert(!dims.contains("trace_id"))
        assert(!dims.contains("span_id"))
        assert(!dims.contains("update_id"))
        assert(!dims.contains("chat_id"))
      }
  }

  test("does not allow properties to overwrite structural EMF fields, dimensions, or metric values") {
    val metric = EmfMetric(
      namespace = "BusInfoBot",
      dimensionSets = NonEmptyList.of(List("Service")),
      dimensions = Map("Service" -> "lambda-ingest"),
      metrics = NonEmptyList.of(MetricDatum.count("WebhookRequests")),
      properties = Map(
        "_aws"            -> "bad",
        "level"           -> "ERROR",
        "Service"         -> "hijacked",
        "WebhookRequests" -> "999",
        "safe_prop"       -> "ok"
      )
    )

    for
      lines  <- Ref.of[IO, Vector[String]](Vector.empty)
      emitter = CloudWatchEmfEmitter.make[IO](recordingSink(lines))
      _      <- emitter.emit(metric)
      out    <- lines.get
    yield
      val cursor = parse(out.head).fold(err => fail(err.toString), identity).hcursor
      assertEquals(cursor.get[String]("level"), Right("INFO"))
      assertEquals(cursor.get[String]("Service"), Right("lambda-ingest"))
      assertEquals(cursor.get[Double]("WebhookRequests"), Right(1.0))
      assertEquals(cursor.get[String]("safe_prop"), Right("ok"))
      assertEquals(cursor.downField("_aws").get[Long]("Timestamp"), Right(fixedEpochMillis))
  }

  test(
    "emitter sanitizes undefined dimension references, duplicate/colliding metrics, and blank entries without failing"
  ) {
    val metric = EmfMetric(
      namespace = "BusInfoBot",
      dimensionSets = NonEmptyList.of(List("Service", "MissingDim", "Service")),
      dimensions = Map("Service" -> "lambda-ingest", "BlankVal" -> "   ", "_aws" -> "ignored"),
      metrics = NonEmptyList.of(
        MetricDatum.count("WebhookRequests", 1L),
        MetricDatum.count("WebhookRequests", 99L),
        MetricDatum.count("Service", 5L),
        MetricDatum.count("   ", 2L)
      )
    )

    for
      lines  <- Ref.of[IO, Vector[String]](Vector.empty)
      emitter = CloudWatchEmfEmitter.make[IO](recordingSink(lines))
      _      <- emitter.emit(metric)
      _      <- emitter.emit(metric.copy(namespace = "   "))
      out    <- lines.get
    yield
      assertEquals(out.size, 2)
      val cursor = parse(out(0)).fold(err => fail(err.toString), identity).hcursor
      assertEquals(cursor.get[Double]("WebhookRequests"), Right(1.0))
      assertEquals(cursor.get[String]("Service"), Right("lambda-ingest"))
      assertEquals(
        cursor.downField("_aws").downField("CloudWatchMetrics").downArray.get[List[List[String]]]("Dimensions"),
        Right(List(List("Service")))
      )
      assert(out(1).contains("Invalid EMF metric dropped"), s"Expected diagnostic output, got: ${out(1)}")
  }

  test("MetricDatum prevents raw non-finite Double construction at compile time") {
    assert(compileErrors("""MetricDatum("Requests", Double.NaN, EmfUnit.Count)""").nonEmpty)
  }
