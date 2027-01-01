package dev.faustin0.bus.bot.serverless

import java.util.UUID

import scala.concurrent.duration.*

import cats.data.NonEmptyList
import cats.effect.{ Clock, IO, Ref }
import cats.effect.std.UUIDGen
import dev.faustin0.bus.bot.observability.*
import io.circe.Json
import io.circe.literal.*
import io.circe.parser.parse
import munit.CatsEffectSuite
import org.typelevel.log4cats.LoggerFactory

class SqsUpdateHandlerSuite extends CatsEffectSuite:
  import ObservabilityTestFixtures.*

  private val uuid1 = UUID.fromString("11111111-2222-3333-4444-555555555555")
  private val uuid2 = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
  private val uuid3 = UUID.fromString("abcdef01-2345-6789-abcd-ef0123456789")
  private val uuid4 = UUID.fromString("22222222-3333-4444-5555-666666666666")
  private val uuid5 = UUID.fromString("33333333-4444-5555-6666-777777777777")
  private val uuid6 = UUID.fromString("44444444-5555-6666-7777-888888888888")

  private val incomingTraceId     = "99887766554433221100ffeeddccbbaa"
  private val incomingTraceparent = s"00-$incomingTraceId-0011223344556677-01"

  private val nowRealTime: FiniteDuration = 1735051015342L.millis

  final private case class SentCall(request: SendMessageRequest, traceCtx: TraceContext)

  final private case class Harness(
    handler: SqsUpdateHandler[IO],
    sent: Ref[IO, Vector[SentCall]],
    logLines: Ref[IO, Vector[String]],
    metrics: Ref[IO, Vector[EmfMetric]]
  ):

    def parsedLogs: IO[Vector[Json]] =
      logLines.get.map(_.map(raw => parse(raw).fold(err => fail(s"Invalid log JSON: $err\n$raw"), identity)))

  private def makeHarness(
    sendOverride: Option[(SendMessageRequest, TraceContext) => IO[Unit]] = None,
    realTime: FiniteDuration = nowRealTime,
    uuids: List[UUID] = List(uuid1, uuid2, uuid3, uuid4, uuid5, uuid6),
    monotonicTicks: List[FiniteDuration]
  ): IO[Harness] =
    for
      sent                   <- Ref.of[IO, Vector[SentCall]](Vector.empty)
      logLines               <- Ref.of[IO, Vector[String]](Vector.empty)
      metrics                <- Ref.of[IO, Vector[EmfMetric]](Vector.empty)
      given UUIDGen[IO]      <- deterministicUUIDGen(uuids)
      given Clock[IO]        <- tickingClock(realTime, monotonicTicks)
      given LoggerFactory[IO] = CloudWatchLoggerFactory.make[IO](
                                  service = ServiceInfo(Configs.ServiceName),
                                  sink = recordingSink(logLines),
                                  minLevel = LogLevel.Trace
                                )
      telegram                = new TelegramClient[IO]:
                                  override def sendMessage(request: SendMessageRequest, traceCtx: TraceContext): IO[Unit] =
                                    sendOverride.fold(sent.update(_ :+ SentCall(request, traceCtx)))(_(request, traceCtx))
      emitter                 = recordingMetricsEmitter(metrics)
      handler                 = new SqsUpdateHandler[IO](telegram, emitter)
    yield Harness(handler, sent, logLines, metrics)

  private def textUpdateBody(
    updateId: Long,
    chatId: Long,
    text: String,
    dateEpochSeconds: Long = 1735051015L,
    messageId: Long = 10L
  ): String =
    json"""{
      "update_id": $updateId,
      "message": {
        "message_id": $messageId,
        "date": $dateEpochSeconds,
        "chat": { "id": $chatId },
        "text": $text
      }
    }""".noSpaces

  private def expectedMetrics(
    outcome: BotOutcome,
    latencyMs: Double,
    properties: Map[String, String]
  ): Vector[EmfMetric] =
    Vector(
      EmfMetric(
        namespace = Configs.MetricsNamespace,
        dimensionSets = NonEmptyList.of(List("Service", "Outcome")),
        dimensions = Map("Service" -> Configs.ServiceName, "Outcome" -> outcome.value),
        metrics = NonEmptyList.of(MetricDatum.count("BotUpdates")),
        properties = properties
      ),
      EmfMetric(
        namespace = Configs.MetricsNamespace,
        dimensionSets = NonEmptyList.of(List("Service")),
        dimensions = Map("Service" -> Configs.ServiceName),
        metrics = NonEmptyList.of(MetricDatum.milliseconds("BotLatencyMs", latencyMs.millis)),
        properties = properties + ("Outcome" -> outcome.value)
      )
    )

  private def recordedCountOutcomes(metrics: Vector[EmfMetric]): Vector[String] =
    metrics.collect {
      case m if m.metrics.head.name == "BotUpdates" => m.dimensions("Outcome")
    }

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

  test("echoes text message with e2e latency, propagates traceparent with rotated spans, and emits replied metric") {
    val record = SqsRecord(
      messageId = "sqs-1",
      body = textUpdateBody(updateId = 201L, chatId = 42L, text = "303 28", dateEpochSeconds = 1735051015L),
      messageGroupId = Some("42"),
      traceparent = Some(incomingTraceparent)
    )

    for
      h       <- makeHarness(
                   uuids = List(uuid1, uuid2),
                   monotonicTicks = List(10.millis, 35500.micros)
                 )
      resp    <- h.handler.handle(SqsEvent(List(record)))
      sent    <- h.sent.get
      logs    <- h.parsedLogs
      metrics <- h.metrics.get
    yield
      assertEquals(resp, SqsBatchResponse.Empty)
      assertEquals(sent.size, 1)
      val call = sent.head
      assertEquals(call.request.chatId, ChatId(42L))
      assertEquals(call.request.text.value, "303 28\n\n⏱ e2e: 342 ms")
      assertEquals(call.traceCtx.traceId, incomingTraceId)
      assertEquals(call.traceCtx.spanId, "aaaaaaaabbbbcccc")

      val expectedHandlerSpanId = "1111111122223333"
      assert(logs.nonEmpty)
      logs.foreach { entry =>
        assertEquals(entry.hcursor.get[String]("trace_id"), Right(incomingTraceId))
        assertEquals(entry.hcursor.get[String]("span_id"), Right(expectedHandlerSpanId))
      }

      assertEquals(
        metrics,
        expectedMetrics(
          outcome = BotOutcome.Replied,
          latencyMs = 25.5,
          properties = Map(
            "trace_id"       -> incomingTraceId,
            "span_id"        -> expectedHandlerSpanId,
            "sqs_message_id" -> "sqs-1",
            "update_id"      -> "201",
            "chat_id"        -> "42",
            "e2e_latency_ms" -> "342"
          )
        )
      )
  }

  test("clamps e2e latency to 0 ms on future or overflowing Telegram message dates") {
    val records = List(
      SqsRecord(
        messageId = "sqs-skew",
        body = textUpdateBody(updateId = 202L, chatId = 42L, text = "Irnerio", dateEpochSeconds = 1735051020L),
        messageGroupId = Some("42")
      ),
      SqsRecord(
        messageId = "sqs-overflow",
        body = textUpdateBody(updateId = 203L, chatId = 42L, text = "303", dateEpochSeconds = 10_000_000_000_000_000L),
        messageGroupId = Some("42")
      )
    )

    for
      h    <- makeHarness(
                realTime = 1735051015000L.millis,
                monotonicTicks = List(1.millis, 2.millis, 3.millis, 4.millis)
              )
      resp <- h.handler.handle(SqsEvent(records))
      sent <- h.sent.get
    yield
      assertEquals(resp, SqsBatchResponse.Empty)
      assertEquals(sent.map(_.request.text.value), Vector("Irnerio\n\n⏱ e2e: 0 ms", "303\n\n⏱ e2e: 0 ms"))
  }

  test("acknowledges unsupported updates and malformed payloads without calling Telegram or leaking body snippets") {
    val secretFragment = "sensitive-malformed-fragment-xyz"
    val records        = List(
      SqsRecord(
        messageId = "sqs-unsupported",
        body = json"""{"update_id":301,"callback_query":{"id":"cb1","from":{"id":42},"data":"refresh"}}""".noSpaces,
        messageGroupId = Some("42"),
        traceparent = Some(incomingTraceparent)
      ),
      SqsRecord(
        messageId = "sqs-bad-json",
        body = s"{$secretFragment",
        messageGroupId = Some("42"),
        traceparent = Some(incomingTraceparent)
      )
    )

    for
      h       <- makeHarness(monotonicTicks = List(1.millis, 3.millis, 5.millis, 7.millis))
      resp    <- h.handler.handle(SqsEvent(records))
      sent    <- h.sent.get
      rawLogs <- h.logLines.get
      metrics <- h.metrics.get
    yield
      assertEquals(resp, SqsBatchResponse.Empty)
      assertEquals(sent, Vector.empty)
      assertNoSensitiveLeaked(rawLogs, metrics, secretFragment)
      assertEquals(recordedCountOutcomes(metrics), Vector("ignored", "ignored"))
  }

  test("acknowledges permanent Telegram 4xx rejection (e.g. 403 bot blocked) with ignored outcome") {
    val record = SqsRecord(
      messageId = "sqs-blocked",
      body = textUpdateBody(updateId = 401L, chatId = 99L, text = "303"),
      messageGroupId = Some("99"),
      traceparent = Some(incomingTraceparent)
    )

    for
      h       <- makeHarness(
                   sendOverride = Some((_, _) =>
                     IO.raiseError(TelegramSendError.PermanentClientError(403, "Forbidden: bot was blocked by the user"))
                   ),
                   monotonicTicks = List(10.millis, 22.millis)
                 )
      resp    <- h.handler.handle(SqsEvent(List(record)))
      metrics <- h.metrics.get
    yield
      assertEquals(resp, SqsBatchResponse.Empty)
      assertEquals(recordedCountOutcomes(metrics), Vector(BotOutcome.Ignored.value))
  }

  test("reports batchItemFailures and preserves FIFO ordering per MessageGroupId while processing other chats") {
    val records = List(
      SqsRecord(
        messageId = "msg-A1",
        body = textUpdateBody(updateId = 501L, chatId = 10L, text = "first for A"),
        messageGroupId = Some("10"),
        traceparent = Some(incomingTraceparent)
      ),
      SqsRecord(
        messageId = "msg-A2",
        body = textUpdateBody(updateId = 502L, chatId = 10L, text = "second for A"),
        messageGroupId = Some("10"),
        traceparent = Some(incomingTraceparent)
      ),
      SqsRecord(
        messageId = "msg-B1",
        body = textUpdateBody(updateId = 503L, chatId = 20L, text = "first for B"),
        messageGroupId = Some("20"),
        traceparent = Some(incomingTraceparent)
      )
    )

    for
      attempted <- Ref.of[IO, Vector[ChatId]](Vector.empty)
      h         <- makeHarness(
                     sendOverride = Some { (req, _) =>
                       attempted.update(_ :+ req.chatId) *> {
                         if req.chatId == ChatId(10L) then
                           IO.raiseError(TelegramSendError.TransientApiError(429, "Too Many Requests", Some(2)))
                         else IO.unit
                       }
                     },
                     monotonicTicks = List(1.millis, 11.millis, 20.millis, 35.millis)
                   )
      resp      <- h.handler.handle(SqsEvent(records))
      calls     <- attempted.get
      metrics   <- h.metrics.get
    yield
      assertEquals(resp, SqsBatchResponse(List(BatchItemFailure("msg-A1"), BatchItemFailure("msg-A2"))))
      // msg-A2 must never be sent after msg-A1 failed; msg-B1 in an independent FIFO group must still be sent.
      assertEquals(calls, Vector(ChatId(10L), ChatId(20L)))
      // Only attempted records emit metrics (no synthetic error metric for FIFO-skipped msg-A2).
      assertEquals(recordedCountOutcomes(metrics), Vector(BotOutcome.Error.value, BotOutcome.Replied.value))
  }

  test("handles empty batches and independent records with no MessageGroupId") {
    val records = List(
      SqsRecord(messageId = "msg-no-group-1", body = textUpdateBody(updateId = 550L, chatId = 1L, text = "fail")),
      SqsRecord(messageId = "msg-no-group-2", body = textUpdateBody(updateId = 551L, chatId = 2L, text = "ok"))
    )

    for
      h         <- makeHarness(
                     sendOverride = Some { (req, _) =>
                       if req.chatId == ChatId(1L) then IO.raiseError(TelegramSendError.TransportFailure("timeout"))
                       else IO.unit
                     },
                     monotonicTicks = List(1.millis, 2.millis, 3.millis, 4.millis)
                   )
      emptyResp <- h.handler.handle(SqsEvent(Nil))
      resp      <- h.handler.handle(SqsEvent(records))
      metrics   <- h.metrics.get
    yield
      assertEquals(emptyResp, SqsBatchResponse.Empty)
      assertEquals(resp, SqsBatchResponse(List(BatchItemFailure("msg-no-group-1"))))
      assertEquals(recordedCountOutcomes(metrics), Vector(BotOutcome.Error.value, BotOutcome.Replied.value))
  }

  test("reports batchItemFailure on 401 Unauthorized and transport failures") {
    val records = List(
      SqsRecord(
        messageId = "msg-unauth",
        body = textUpdateBody(updateId = 601L, chatId = 11L, text = "hi"),
        messageGroupId = Some("11")
      ),
      SqsRecord(
        messageId = "msg-net",
        body = textUpdateBody(updateId = 602L, chatId = 12L, text = "hi"),
        messageGroupId = Some("12")
      )
    )

    for
      h       <- makeHarness(
                   sendOverride = Some { (req, _) =>
                     if req.chatId == ChatId(11L) then IO.raiseError(TelegramSendError.Unauthorized("Unauthorized"))
                     else IO.raiseError(TelegramSendError.TransportFailure("Connection reset"))
                   },
                   monotonicTicks = List(1.millis, 5.millis, 6.millis, 12.millis)
                 )
      resp    <- h.handler.handle(SqsEvent(records))
      metrics <- h.metrics.get
    yield
      assertEquals(resp, SqsBatchResponse(List(BatchItemFailure("msg-unauth"), BatchItemFailure("msg-net"))))
      assertEquals(recordedCountOutcomes(metrics), Vector(BotOutcome.Error.value, BotOutcome.Error.value))
  }
