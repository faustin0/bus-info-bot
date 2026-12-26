package dev.faustin0.bus.bot.observability

import scala.concurrent.duration.*

import cats.Applicative
import cats.data.NonEmptyList
import cats.effect.{ Clock, IO, Ref }
import io.circe.Json
import io.circe.parser.parse
import munit.CatsEffectSuite

class CloudWatchEmfEmitterSuite extends CatsEffectSuite:

  private val fixedEpochMillis = 1700000000123L

  // Lightweight deterministic Clock[IO] avoids pulling in cats-effect-testkit just for fixed timestamps.
  private given Clock[IO] = new Clock[IO]:
    override def applicative: Applicative[IO]  = Applicative[IO]
    override def monotonic: IO[FiniteDuration] = IO.pure(Duration.Zero)
    override def realTime: IO[FiniteDuration]  = IO.pure(fixedEpochMillis.millis)

  test("emits valid CloudWatch EMF JSON with timestamp, dimensions, metrics, and high-cardinality properties") {
    val metric = EmfMetric(
      namespace = "BusInfoBot",
      dimensionSets = NonEmptyList.of(List("Service", "Outcome"), List("Service")),
      dimensions = Map("Service" -> "lambda-ingest", "Outcome" -> "accepted"),
      metrics = NonEmptyList.of(
        MetricDatum("WebhookRequests", 1.0, EmfUnit.Count),
        MetricDatum("SqsPublishLatencyMs", 14.5, EmfUnit.Milliseconds)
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
      emitter = CloudWatchEmfEmitter.make[IO](line => lines.update(_ :+ line))
      _      <- emitter.emit(metric)
      out    <- lines.get
    yield
      assertEquals(out.size, 1)
      val raw = out.head
      assert(!raw.contains("\n"))

      val parsed = parse(raw)
      assertEquals(
        parsed,
        Right(
          Json.obj(
            "_aws"                -> Json.obj(
              "Timestamp"         -> Json.fromLong(fixedEpochMillis),
              "CloudWatchMetrics" -> Json.arr(
                Json.obj(
                  "Namespace"  -> Json.fromString("BusInfoBot"),
                  "Dimensions" -> Json.arr(
                    Json.arr(Json.fromString("Service"), Json.fromString("Outcome")),
                    Json.arr(Json.fromString("Service"))
                  ),
                  "Metrics"    -> Json.arr(
                    Json.obj("Name" -> Json.fromString("WebhookRequests"), "Unit" -> Json.fromString("Count")),
                    Json.obj(
                      "Name"        -> Json.fromString("SqsPublishLatencyMs"),
                      "Unit"        -> Json.fromString("Milliseconds")
                    )
                  )
                )
              )
            ),
            "level"               -> Json.fromString("INFO"),
            "Outcome"             -> Json.fromString("accepted"),
            "Service"             -> Json.fromString("lambda-ingest"),
            "WebhookRequests"     -> Json.fromDoubleOrNull(1.0),
            "SqsPublishLatencyMs" -> Json.fromDoubleOrNull(14.5),
            "chat_id"             -> Json.fromString("555"),
            "span_id"             -> Json.fromString("00f067aa0ba902b7"),
            "trace_id"            -> Json.fromString("4bf92f3577b34da6a3ce929d0e0e4736"),
            "update_id"           -> Json.fromString("901")
          )
        )
      )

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
      metrics = NonEmptyList.of(MetricDatum("WebhookRequests", 1.0, EmfUnit.Count)),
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
      emitter = CloudWatchEmfEmitter.make[IO](line => lines.update(_ :+ line))
      _      <- emitter.emit(metric)
      out    <- lines.get
    yield
      val cursor = parse(out.head).toOption.get.hcursor
      assertEquals(cursor.get[String]("level"), Right("INFO"))
      assertEquals(cursor.get[String]("Service"), Right("lambda-ingest"))
      assertEquals(cursor.get[Double]("WebhookRequests"), Right(1.0))
      assertEquals(cursor.get[String]("safe_prop"), Right("ok"))
      assertEquals(cursor.downField("_aws").get[Long]("Timestamp"), Right(fixedEpochMillis))
  }
