package dev.faustin0.bus.bot.ingest

import java.util.UUID

import scala.concurrent.duration.*

import cats.data.NonEmptyList
import cats.effect.{ Clock, IO, Ref }
import cats.effect.std.UUIDGen
import dev.faustin0.bus.bot.observability.*
import io.circe.Json
import io.circe.parser.parse
import munit.CatsEffectSuite
import org.typelevel.log4cats.LoggerFactory

class WebhookHandlerSuite extends CatsEffectSuite:
  import ObservabilityTestFixtures.*

  private val validRawSecret = "super-secret-telegram-token-123"
  private val validSecret    = WebhookSecret.from(validRawSecret).getOrElse(fail("Expected valid WebhookSecret"))

  private val uuid1 = UUID.fromString("11111111-2222-3333-4444-555555555555")
  private val uuid2 = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
  private val uuid3 = UUID.fromString("abcdef01-2345-6789-abcd-ef0123456789")

  private val defaultTraceCtx =
    TraceContext
      .of("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", "01")
      .getOrElse(fail("Expected valid TraceContext"))

  private val defaultChildTraceparent =
    "00-4bf92f3577b34da6a3ce929d0e0e4736-1111111122223333-01"

  final private case class Harness(
    handler: WebhookHandler[IO],
    queue: Ref[IO, List[SqsMessage]],
    logLines: Ref[IO, Vector[String]],
    metrics: Ref[IO, Vector[EmfMetric]]
  ):

    def parsedLogs: IO[Vector[Json]] =
      logLines.get.map(_.map(raw => parse(raw).fold(err => fail(s"Invalid log JSON: $err\n$raw"), identity)))

  private def makeHarness(
    publishOverride: Option[SqsMessage => IO[Unit]] = None,
    sinkOverride: Option[LogSink[IO]] = None,
    metricsOverride: Option[MetricsEmitter[IO]] = None,
    uuids: List[UUID] = List(uuid1, uuid2, uuid3),
    monotonicTicks: List[FiniteDuration] = List(10.millis, 25500.micros)
  ): IO[Harness] =
    for
      queue                  <- Ref.of[IO, List[SqsMessage]](Nil)
      logLines               <- Ref.of[IO, Vector[String]](Vector.empty)
      metrics                <- Ref.of[IO, Vector[EmfMetric]](Vector.empty)
      given UUIDGen[IO]      <- deterministicUUIDGen(uuids)
      given Clock[IO]        <- tickingClock(Duration.Zero, monotonicTicks)
      // Do NOT pre-seed trace_id / span_id on the factory: WebhookHandler itself must attach them.
      given LoggerFactory[IO] = CloudWatchLoggerFactory.make[IO](
                                  service = ServiceInfo(Configs.ServiceName),
                                  sink = sinkOverride.getOrElse(recordingSink(logLines)),
                                  minLevel = LogLevel.Trace
                                )
      pub                     = new SqsPublisher[IO]:
                                  override def publish(msg: SqsMessage): IO[Unit] =
                                    publishOverride.fold(queue.update(_ :+ msg))(_(msg))
      emitter                 = metricsOverride.getOrElse(recordingMetricsEmitter(metrics))
      handler                 = new WebhookHandler[IO](validSecret, pub, emitter)
    yield Harness(handler, queue, logLines, metrics)

  private def expectedMetric(
    outcome: WebhookOutcome,
    latencyMs: Double,
    traceCtx: TraceContext = defaultTraceCtx,
    extraProps: Map[String, String] = Map.empty
  ): EmfMetric =
    EmfMetric(
      namespace = Configs.MetricsNamespace,
      dimensionSets = NonEmptyList.of(List("Service", "Outcome"), List("Service")),
      dimensions = Map("Service" -> Configs.ServiceName, "Outcome" -> outcome.value),
      metrics = NonEmptyList.of(
        MetricDatum.count("WebhookRequests"),
        MetricDatum.milliseconds("WebhookLatencyMs", latencyMs.millis)
      ),
      properties = traceCtx.correlationContext ++ extraProps
    )

  private def assertNoSensitiveLeaked(
    logs: Vector[String],
    metrics: Vector[EmfMetric],
    forbiddenValues: String*
  ): Unit =
    forbiddenValues.foreach { forbidden =>
      assert(logs.forall(!_.contains(forbidden)), s"Log output must not contain sensitive value: $forbidden")
      assert(
        metrics.forall(m =>
          !m.dimensions.values.exists(_.contains(forbidden)) &&
            !m.properties.values.exists(_.contains(forbidden))
        ),
        s"Emitted metrics must not contain sensitive value: $forbidden"
      )
    }

  test("returns 403, emits unauthorized metric, and does not leak secret when header is missing") {
    val body = """{"update_id":101,"message":{"chat":{"id":42},"text":"303"}}"""
    for
      h         <- makeHarness(monotonicTicks = List(1.millis, 2500.micros))
      resp      <- h.handler.handle(WebhookRequest(headers = Map.empty, rawBody = body), defaultTraceCtx)
      published <- h.queue.get
      rawLogs   <- h.logLines.get
      metrics   <- h.metrics.get
    yield
      assertEquals(resp, HttpResponse(403, "Forbidden"))
      assertEquals(published, Nil)
      assertNoSensitiveLeaked(rawLogs, metrics, validRawSecret)
      assertEquals(metrics, Vector(expectedMetric(WebhookOutcome.Unauthorized, latencyMs = 1.5)))
  }

  test("returns 403, emits unauthorized metrics, and does not leak tokens when secret token header is wrong") {
    val body         = """{"update_id":102,"message":{"chat":{"id":42},"text":"303"}}"""
    val wrongSameLen = "super-secret-telegram-token-999"
    for
      h           <- makeHarness(monotonicTicks = List(1.millis, 2.millis, 3.millis, 4.millis))
      respShort   <- h.handler.handle(
                       WebhookRequest(
                         headers = Map("x-telegram-bot-api-secret-token" -> "wrong"),
                         rawBody = body
                       ),
                       defaultTraceCtx
                     )
      respSameLen <- h.handler.handle(
                       WebhookRequest(
                         headers = Map("x-telegram-bot-api-secret-token" -> wrongSameLen),
                         rawBody = body
                       ),
                       defaultTraceCtx
                     )
      published   <- h.queue.get
      rawLogs     <- h.logLines.get
      metrics     <- h.metrics.get
    yield
      assertEquals(respShort, HttpResponse(403, "Forbidden"))
      assertEquals(respSameLen, HttpResponse(403, "Forbidden"))
      assertEquals(published, Nil)
      assertNoSensitiveLeaked(rawLogs, metrics, validRawSecret, wrongSameLen, "wrong")
      assertEquals(
        metrics,
        Vector(
          expectedMetric(WebhookOutcome.Unauthorized, latencyMs = 1.0),
          expectedMetric(WebhookOutcome.Unauthorized, latencyMs = 1.0)
        )
      )
  }

  test("propagates incoming traceId with rotated spanId to SQS, metrics, and logs") {
    val incomingHeader = "00-99887766554433221100ffeeddccbbaa-0011223344556677-01"
    val body           = """{"update_id":103,"message":{"chat":{"id":42},"text":"303"}}"""
    for
      given UUIDGen[IO] <- deterministicUUIDGen(List(uuid1))
      incomingCtx       <- TraceContext.fromHeaderOrNew[IO](Some(incomingHeader))
      h                 <- makeHarness(
                             uuids = List(uuid3),
                             monotonicTicks = List(100.millis, 118500.micros)
                           )
      resp              <- h.handler.handle(
                             WebhookRequest(
                               headers = Map(
                                 "X-Telegram-Bot-Api-Secret-Token" -> validRawSecret,
                                 "traceparent"                     -> incomingHeader
                               ),
                               rawBody = body
                             ),
                             incomingCtx
                           )
      published         <- h.queue.get
      rawLogs           <- h.logLines.get
      logs              <- h.parsedLogs
      metrics           <- h.metrics.get
    yield
      assertEquals(resp, HttpResponse(200, "OK"))
      assertEquals(incomingCtx.traceId, "99887766554433221100ffeeddccbbaa")
      assertEquals(incomingCtx.spanId, "1111111122223333")

      assertEquals(
        published,
        List(
          SqsMessage(
            body = body,
            groupId = "42",
            deduplicationId = "103",
            traceparent = "00-99887766554433221100ffeeddccbbaa-abcdef0123456789-01"
          )
        )
      )

      assertNoSensitiveLeaked(rawLogs, metrics, validRawSecret)
      assert(logs.nonEmpty)
      logs.foreach { entry =>
        assertEquals(entry.hcursor.get[String]("trace_id"), Right(incomingCtx.traceId))
        assertEquals(entry.hcursor.get[String]("span_id"), Right(incomingCtx.spanId))
      }

      assertEquals(
        metrics,
        Vector(
          expectedMetric(
            outcome = WebhookOutcome.Accepted,
            latencyMs = 18.5,
            traceCtx = incomingCtx,
            extraProps = Map("chat_id" -> "42", "update_id" -> "103")
          )
        )
      )
  }

  private val validUpdateCases: List[(String, String, String, String)] = List(
    (
      "message",
      """{ "update_id": 201, "message": { "chat": { "id": 123456 }, "text": "303 28" } }""",
      "123456",
      "201"
    ),
    (
      "edited_message",
      """{"update_id":202,"edited_message":{"chat":{"id":223344},"text":"edited"}}""",
      "223344",
      "202"
    ),
    (
      "callback_query with message.chat.id",
      """{"update_id":203,"callback_query":{"id":"cb1","from":{"id":999},"message":{"chat":{"id":556677}},"data":"refresh"}}""",
      "556677",
      "203"
    ),
    (
      "callback_query fallback to from.id",
      """{"update_id":204,"callback_query":{"id":"cb2","from":{"id":998877},"data":"inline"}}""",
      "998877",
      "204"
    ),
    (
      "my_chat_member",
      """{"update_id":205,"my_chat_member":{"chat":{"id":-100999888777},"new_chat_member":{"status":"kicked"}}}""",
      "-100999888777",
      "205"
    ),
    (
      "channel_post",
      """{"update_id":206,"channel_post":{"chat":{"id":-1001234567890},"text":"post"}}""",
      "-1001234567890",
      "206"
    ),
    (
      "edited_channel_post",
      """{"update_id":207,"edited_channel_post":{"chat":{"id":-1007654321},"text":"edited post"}}""",
      "-1007654321",
      "207"
    ),
    (
      "inline_query",
      """{"update_id":208,"inline_query":{"id":"iq1","from":{"id":777111},"query":"stazione"}}""",
      "777111",
      "208"
    )
  )

  validUpdateCases.foreach { case (label, rawPayload, expectedGroupId, expectedDedupId) =>
    test(s"publishes valid $label payload with exact raw body, groupId, deduplicationId, and traceparent") {
      for
        h         <- makeHarness()
        resp      <- h.handler.handle(
                       WebhookRequest(
                         headers = Map("x-telegram-bot-api-secret-token" -> validRawSecret),
                         rawBody = rawPayload
                       ),
                       defaultTraceCtx
                     )
        published <- h.queue.get
      yield
        assertEquals(resp, HttpResponse(200, "OK"))
        assertEquals(
          published,
          List(
            SqsMessage(
              body = rawPayload,
              groupId = expectedGroupId,
              deduplicationId = expectedDedupId,
              traceparent = defaultChildTraceparent
            )
          )
        )
    }
  }

  test("uses update-<update_id> as groupId and omits chat_id from metric properties when update has no chat id") {
    val rawPayload = """{"update_id":777,"poll":{"id":"poll-1","question":"Which bus?"}}"""
    for
      h         <- makeHarness()
      resp      <- h.handler.handle(
                     WebhookRequest(
                       headers = Map("x-telegram-bot-api-secret-token" -> validRawSecret),
                       rawBody = rawPayload
                     ),
                     defaultTraceCtx
                   )
      published <- h.queue.get
      metrics   <- h.metrics.get
    yield
      assertEquals(resp, HttpResponse(200, "OK"))
      assertEquals(
        published,
        List(
          SqsMessage(
            body = rawPayload,
            groupId = "update-777",
            deduplicationId = "777",
            traceparent = defaultChildTraceparent
          )
        )
      )
      assertEquals(metrics.size, 1)
      assertEquals(metrics.head.properties.get("update_id"), Some("777"))
      assertEquals(metrics.head.properties.get("chat_id"), None)
  }

  test("returns 200 Ignored, emits ignored metric, and never leaks webhook secret on malformed payloads") {
    for
      h         <- makeHarness(monotonicTicks = List(10.millis, 13250.micros, 20.millis, 22.millis))
      resp1     <- h.handler.handle(
                     WebhookRequest(
                       headers = Map("x-telegram-bot-api-secret-token" -> validRawSecret),
                       rawBody = "{not-valid-json"
                     ),
                     defaultTraceCtx
                   )
      resp2     <- h.handler.handle(
                     WebhookRequest(
                       headers = Map("x-telegram-bot-api-secret-token" -> validRawSecret),
                       rawBody = """"non-object-root""""
                     ),
                     defaultTraceCtx
                   )
      published <- h.queue.get
      rawLogs   <- h.logLines.get
      metrics   <- h.metrics.get
    yield
      assertEquals(resp1, HttpResponse(200, "Ignored"))
      assertEquals(resp2, HttpResponse(200, "Ignored"))
      assertEquals(published, Nil)
      assertNoSensitiveLeaked(rawLogs, metrics, validRawSecret)
      assertEquals(
        metrics,
        Vector(
          expectedMetric(WebhookOutcome.Ignored, latencyMs = 3.25),
          expectedMetric(WebhookOutcome.Ignored, latencyMs = 2.0)
        )
      )
  }

  test("returns 200 Ignored and emits ignored metric when update_id is missing") {
    for
      h         <- makeHarness(monotonicTicks = List(2.millis, 4500.micros))
      resp      <- h.handler.handle(
                     WebhookRequest(
                       headers = Map("x-telegram-bot-api-secret-token" -> validRawSecret),
                       rawBody = """{"message":{"chat":{"id":42},"text":"hello"}}"""
                     ),
                     defaultTraceCtx
                   )
      published <- h.queue.get
      metrics   <- h.metrics.get
    yield
      assertEquals(resp, HttpResponse(200, "Ignored"))
      assertEquals(published, Nil)
      assertEquals(metrics, Vector(expectedMetric(WebhookOutcome.Ignored, latencyMs = 2.5)))
  }

  test("returns 500 Internal Error and emits error metric when SQS publish fails") {
    val rawPayload = """{"update_id":500,"message":{"chat":{"id":42},"text":"303"}}"""
    val boom       = new RuntimeException("SQS throttled")
    for
      h       <- makeHarness(
                   publishOverride = Some(_ => IO.raiseError(boom)),
                   monotonicTicks = List(5.millis, 47.millis)
                 )
      resp    <- h.handler.handle(
                   WebhookRequest(
                     headers = Map("x-telegram-bot-api-secret-token" -> validRawSecret),
                     rawBody = rawPayload
                   ),
                   defaultTraceCtx
                 )
      rawLogs <- h.logLines.get
      metrics <- h.metrics.get
    yield
      assertEquals(resp, HttpResponse(500, "Internal Error"))
      assertNoSensitiveLeaked(rawLogs, metrics, validRawSecret)
      assertEquals(
        metrics,
        Vector(
          expectedMetric(
            outcome = WebhookOutcome.Error,
            latencyMs = 42.0,
            extraProps = Map("chat_id" -> "42", "update_id" -> "500")
          )
        )
      )
  }
