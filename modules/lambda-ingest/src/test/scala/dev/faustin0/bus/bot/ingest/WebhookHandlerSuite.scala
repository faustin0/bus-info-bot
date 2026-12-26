package dev.faustin0.bus.bot.ingest

import java.util.UUID

import scala.concurrent.duration.*

import cats.effect.{ Clock, IO, Ref }
import cats.effect.std.UUIDGen
import dev.faustin0.bus.bot.observability.{
  CloudWatchEmfEmitter,
  CloudWatchLoggerFactory,
  LogLevel,
  ObservabilityTestFixtures,
  ServiceInfo,
  TraceContext
}
import io.circe.Json
import io.circe.literal.*
import io.circe.parser.parse
import munit.CatsEffectSuite
import org.typelevel.log4cats.LoggerFactory

class WebhookHandlerSuite extends CatsEffectSuite:
  import ObservabilityTestFixtures.*

  private val validSecret       = "super-secret-telegram-token-123"
  private val fixedRealTime     = 1.hour + 2.minutes + 3.seconds + 456.millis
  private val fixedEpochMillis  = fixedRealTime.toMillis
  private val expectedTimestamp = "1970-01-01T01:02:03.456Z"
  private val invocationId      = "aws-req-001"
  private val handlerLoggerName = "dev.faustin0.bus.bot.ingest.WebhookHandler"

  private val uuid1 = UUID.fromString("11111111-2222-3333-4444-555555555555")
  private val uuid2 = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
  private val uuid3 = UUID.fromString("abcdef01-2345-6789-abcd-ef0123456789")

  private val defaultTraceCtx =
    TraceContext("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", "01")

  private val defaultChildTraceparent =
    "00-4bf92f3577b34da6a3ce929d0e0e4736-1111111122223333-01"

  final private case class Harness(
    handler: WebhookHandler[IO],
    queue: Ref[IO, List[SqsMessage]],
    logLines: Ref[IO, Vector[String]],
    emfLines: Ref[IO, Vector[String]]
  ):

    def parsedLogs: IO[Vector[Json]] =
      logLines.get.map(_.map(raw => parse(raw).fold(err => fail(s"Invalid log JSON: $err\n$raw"), identity)))

    def parsedEmf: IO[Vector[Json]] =
      emfLines.get.map(_.map(raw => parse(raw).fold(err => fail(s"Invalid EMF JSON: $err\n$raw"), identity)))

  private def makeHarness(
    publishOverride: Option[SqsMessage => IO[Unit]] = None,
    traceCtx: TraceContext = defaultTraceCtx,
    uuids: List[UUID] = List(uuid1, uuid2, uuid3),
    monotonicTicks: List[FiniteDuration] = List(10.millis, 25500.micros)
  ): IO[Harness] =
    for
      queue                  <- Ref.of[IO, List[SqsMessage]](Nil)
      logLines               <- Ref.of[IO, Vector[String]](Vector.empty)
      emfLines               <- Ref.of[IO, Vector[String]](Vector.empty)
      given UUIDGen[IO]      <- deterministicUUIDGen(uuids)
      given Clock[IO]        <- tickingClock(fixedRealTime, monotonicTicks)
      given LoggerFactory[IO] = CloudWatchLoggerFactory.make[IO](
                                  service = ServiceInfo("lambda-ingest", Some("v1.0.0")),
                                  sink = recordingSink(logLines),
                                  minLevel = LogLevel.Info,
                                  baseCtx = Map(
                                    "invocation_id" -> invocationId,
                                    "trace_id"      -> traceCtx.traceId,
                                    "span_id"       -> traceCtx.spanId
                                  )
                                )
      emfEmitter              = CloudWatchEmfEmitter.make[IO](recordingSink(emfLines))
      pub                     = new SqsPublisher[IO]:
                                  override def publish(msg: SqsMessage): IO[Unit] =
                                    publishOverride.fold(queue.update(_ :+ msg))(_(msg))
      handler                 = new WebhookHandler[IO](validSecret, pub, emfEmitter)
    yield Harness(handler, queue, logLines, emfLines)

  test(
    "returns 403, emits WARN structured log and Unauthorized EMF metric without leaking secret when header missing"
  ) {
    val body = """{"update_id":101,"message":{"chat":{"id":42},"text":"303"}}"""
    for
      h         <- makeHarness(monotonicTicks = List(1.millis, 2500.micros))
      resp      <- h.handler.handle(WebhookRequest(headers = Map.empty, rawBody = body), defaultTraceCtx)
      published <- h.queue.get
      rawLogs   <- h.logLines.get
      logs      <- h.parsedLogs
      emfs      <- h.parsedEmf
    yield
      assertEquals(resp, HttpResponse(403, "Forbidden"))
      assertEquals(published, Nil)
      assert(!rawLogs.head.contains(validSecret))

      assertEquals(
        logs,
        Vector(
          json"""{
            "timestamp": $expectedTimestamp,
            "level": "WARN",
            "message": "Unauthorized webhook request",
            "logger": $handlerLoggerName,
            "service": { "name": "lambda-ingest", "version": "v1.0.0" },
            "faas": { "invocation_id": $invocationId },
            "trace_id": ${defaultTraceCtx.traceId},
            "span_id": ${defaultTraceCtx.spanId},
            "attributes": { "reason": "missing_header" }
          }"""
        )
      )

      assertEquals(
        emfs,
        Vector(
          json"""{
            "_aws": {
              "Timestamp": $fixedEpochMillis,
              "CloudWatchMetrics": [
                {
                  "Namespace": "BusInfoBot",
                  "Dimensions": [["Service", "Outcome"], ["Service"]],
                  "Metrics": [
                    { "Name": "WebhookRequests", "Unit": "Count" },
                    { "Name": "WebhookLatencyMs", "Unit": "Milliseconds" }
                  ]
                }
              ]
            },
            "level": "INFO",
            "Outcome": "unauthorized",
            "Service": "lambda-ingest",
            "WebhookRequests": 1.0,
            "WebhookLatencyMs": 1.5,
            "span_id": ${defaultTraceCtx.spanId},
            "trace_id": ${defaultTraceCtx.traceId}
          }"""
        )
      )
  }

  test("returns 403, logs warning without leaking tokens, and does not publish when secret token header is wrong") {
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
      logs        <- h.parsedLogs
      emfs        <- h.parsedEmf
    yield
      assertEquals(respShort, HttpResponse(403, "Forbidden"))
      assertEquals(respSameLen, HttpResponse(403, "Forbidden"))
      assertEquals(published, Nil)
      assertEquals(emfs.size, 2)
      assert(rawLogs.forall(w => !w.contains(validSecret) && !w.contains(wrongSameLen) && !w.contains("wrong")))

      val expectedWarn =
        json"""{
          "timestamp": $expectedTimestamp,
          "level": "WARN",
          "message": "Unauthorized webhook request",
          "logger": $handlerLoggerName,
          "service": { "name": "lambda-ingest", "version": "v1.0.0" },
          "faas": { "invocation_id": $invocationId },
          "trace_id": ${defaultTraceCtx.traceId},
          "span_id": ${defaultTraceCtx.spanId},
          "attributes": { "reason": "token_mismatch" }
        }"""
      assertEquals(logs, Vector(expectedWarn, expectedWarn))
  }

  test("SecretVerifier returns typed failures for empty expected secret, missing header, and mismatch") {
    assertEquals(
      SecretVerifier.verify(Map("x-telegram-bot-api-secret-token" -> validSecret), ""),
      Left(SecretVerificationError.EmptyExpectedSecret)
    )
    assertEquals(
      SecretVerifier.verify(Map.empty, validSecret),
      Left(SecretVerificationError.MissingHeader)
    )
    assertEquals(
      SecretVerifier.verify(Map("x-telegram-bot-api-secret-token" -> "short"), validSecret),
      Left(SecretVerificationError.TokenMismatch(providedLength = 5, expectedLength = validSecret.length))
    )
    assertEquals(
      SecretVerifier.verify(Map("X-Telegram-Bot-Api-Secret-Token" -> validSecret), validSecret),
      Right(())
    )
  }

  test("preserves incoming traceId, rotates spanId into SQS traceparent, logs INFO, and emits Accepted + latency EMF") {
    val incomingHeader = "00-99887766554433221100ffeeddccbbaa-0011223344556677-01"
    val body           = """{"update_id":103,"message":{"chat":{"id":42},"text":"303"}}"""
    for
      given UUIDGen[IO] <- deterministicUUIDGen(List(uuid1))
      incomingCtx       <- TraceContext.fromHeaderOrNew[IO](Some(incomingHeader))
      h                 <- makeHarness(
                             traceCtx = incomingCtx,
                             uuids = List(uuid3),
                             monotonicTicks = List(100.millis, 118500.micros)
                           )
      resp              <- h.handler.handle(
                             WebhookRequest(
                               headers = Map(
                                 "X-Telegram-Bot-Api-Secret-Token" -> validSecret,
                                 "traceparent"                     -> incomingHeader
                               ),
                               rawBody = body
                             ),
                             incomingCtx
                           )
      published         <- h.queue.get
      logs              <- h.parsedLogs
      emfs              <- h.parsedEmf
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

      assertEquals(
        logs,
        Vector(
          json"""{
            "timestamp": $expectedTimestamp,
            "level": "INFO",
            "message": "Update forwarded to SQS",
            "logger": $handlerLoggerName,
            "service": { "name": "lambda-ingest", "version": "v1.0.0" },
            "faas": { "invocation_id": $invocationId },
            "trace_id": ${incomingCtx.traceId},
            "span_id": ${incomingCtx.spanId},
            "attributes": { "chat_id": "42", "update_id": "103" }
          }"""
        )
      )

      assertEquals(
        emfs,
        Vector(
          json"""{
            "_aws": {
              "Timestamp": $fixedEpochMillis,
              "CloudWatchMetrics": [
                {
                  "Namespace": "BusInfoBot",
                  "Dimensions": [["Service", "Outcome"], ["Service"]],
                  "Metrics": [
                    { "Name": "WebhookRequests", "Unit": "Count" },
                    { "Name": "WebhookLatencyMs", "Unit": "Milliseconds" }
                  ]
                }
              ]
            },
            "level": "INFO",
            "Outcome": "accepted",
            "Service": "lambda-ingest",
            "WebhookRequests": 1.0,
            "WebhookLatencyMs": 18.5,
            "chat_id": "42",
            "span_id": ${incomingCtx.spanId},
            "trace_id": ${incomingCtx.traceId},
            "update_id": "103"
          }"""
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
                         headers = Map("x-telegram-bot-api-secret-token" -> validSecret),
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

  test("uses update-<update_id> as groupId and omits chat_id attribute when update has no chat id") {
    val rawPayload = """{"update_id":777,"poll":{"id":"poll-1","question":"Which bus?"}}"""
    for
      h         <- makeHarness()
      resp      <- h.handler.handle(
                     WebhookRequest(
                       headers = Map("x-telegram-bot-api-secret-token" -> validSecret),
                       rawBody = rawPayload
                     ),
                     defaultTraceCtx
                   )
      published <- h.queue.get
      logs      <- h.parsedLogs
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
      assertEquals(
        logs,
        Vector(
          json"""{
            "timestamp": $expectedTimestamp,
            "level": "INFO",
            "message": "Update forwarded to SQS",
            "logger": $handlerLoggerName,
            "service": { "name": "lambda-ingest", "version": "v1.0.0" },
            "faas": { "invocation_id": $invocationId },
            "trace_id": ${defaultTraceCtx.traceId},
            "span_id": ${defaultTraceCtx.spanId},
            "attributes": { "update_id": "777" }
          }"""
        )
      )
  }

  test("returns None chatId when nested chat id fields have unexpected shapes") {
    assertEquals(
      TelegramUpdateParser.parse("""{"update_id":778,"message":{"chat":{"id":""}}}"""),
      Right(TelegramMeta(updateId = 778L, chatId = None))
    )
    assertEquals(
      TelegramUpdateParser.parse("""{"update_id":779,"message":"unexpected"}"""),
      Right(TelegramMeta(updateId = 779L, chatId = None))
    )
    assertEquals(
      TelegramUpdateParser.parse("""{"update_id":780,"callback_query":{"message":"unexpected","from":{"id":999}}}"""),
      Right(TelegramMeta(updateId = 780L, chatId = Some("999")))
    )
    assertEquals(
      TelegramUpdateParser.parse("""{"update_id":781,"message":{"chat":{"id":"chat-str"}}}"""),
      Right(TelegramMeta(updateId = 781L, chatId = Some("chat-str")))
    )
  }

  test("returns 200 Ignored, logs WARN with reason, and emits Ignored EMF metric on malformed JSON") {
    for
      h         <- makeHarness(monotonicTicks = List(10.millis, 13250.micros))
      resp      <- h.handler.handle(
                     WebhookRequest(
                       headers = Map("x-telegram-bot-api-secret-token" -> validSecret),
                       rawBody = "{not-valid-json"
                     ),
                     defaultTraceCtx
                   )
      published <- h.queue.get
      logs      <- h.parsedLogs
      emfs      <- h.parsedEmf
    yield
      assertEquals(resp, HttpResponse(200, "Ignored"))
      assertEquals(published, Nil)
      assertEquals(logs.size, 1)
      val logCursor = logs.head.hcursor
      assertEquals(logCursor.get[String]("level"), Right("WARN"))
      assertEquals(logCursor.get[String]("message"), Right("Malformed or non-update Telegram payload ignored"))
      assert(logCursor.downField("attributes").get[String]("reason").exists(_.startsWith("invalid_json:")))

      assertEquals(
        emfs,
        Vector(
          json"""{
            "_aws": {
              "Timestamp": $fixedEpochMillis,
              "CloudWatchMetrics": [
                {
                  "Namespace": "BusInfoBot",
                  "Dimensions": [["Service", "Outcome"], ["Service"]],
                  "Metrics": [
                    { "Name": "WebhookRequests", "Unit": "Count" },
                    { "Name": "WebhookLatencyMs", "Unit": "Milliseconds" }
                  ]
                }
              ]
            },
            "level": "INFO",
            "Outcome": "ignored",
            "Service": "lambda-ingest",
            "WebhookRequests": 1.0,
            "WebhookLatencyMs": 3.25,
            "span_id": ${defaultTraceCtx.spanId},
            "trace_id": ${defaultTraceCtx.traceId}
          }"""
        )
      )
  }

  test("returns 200 Ignored, logs WARN with missing_update_id, and emits Ignored EMF metric when update_id missing") {
    for
      h         <- makeHarness(monotonicTicks = List(2.millis, 4500.micros))
      resp      <- h.handler.handle(
                     WebhookRequest(
                       headers = Map("x-telegram-bot-api-secret-token" -> validSecret),
                       rawBody = """{"message":{"chat":{"id":42},"text":"hello"}}"""
                     ),
                     defaultTraceCtx
                   )
      published <- h.queue.get
      logs      <- h.parsedLogs
      emfs      <- h.parsedEmf
    yield
      assertEquals(resp, HttpResponse(200, "Ignored"))
      assertEquals(published, Nil)
      assertEquals(
        logs,
        Vector(
          json"""{
            "timestamp": $expectedTimestamp,
            "level": "WARN",
            "message": "Malformed or non-update Telegram payload ignored",
            "logger": $handlerLoggerName,
            "service": { "name": "lambda-ingest", "version": "v1.0.0" },
            "faas": { "invocation_id": $invocationId },
            "trace_id": ${defaultTraceCtx.traceId},
            "span_id": ${defaultTraceCtx.spanId},
            "attributes": { "reason": "missing_update_id" }
          }"""
        )
      )
      assertEquals(
        emfs,
        Vector(
          json"""{
            "_aws": {
              "Timestamp": $fixedEpochMillis,
              "CloudWatchMetrics": [
                {
                  "Namespace": "BusInfoBot",
                  "Dimensions": [["Service", "Outcome"], ["Service"]],
                  "Metrics": [
                    { "Name": "WebhookRequests", "Unit": "Count" },
                    { "Name": "WebhookLatencyMs", "Unit": "Milliseconds" }
                  ]
                }
              ]
            },
            "level": "INFO",
            "Outcome": "ignored",
            "Service": "lambda-ingest",
            "WebhookRequests": 1.0,
            "WebhookLatencyMs": 2.5,
            "span_id": ${defaultTraceCtx.spanId},
            "trace_id": ${defaultTraceCtx.traceId}
          }"""
        )
      )
  }

  test("returns 500 Internal Error, logs ERROR with throwable, and emits Error + latency EMF when SQS publish fails") {
    val rawPayload = """{"update_id":500,"message":{"chat":{"id":42},"text":"303"}}"""
    val boom       = new RuntimeException("SQS throttled")
    for
      h    <- makeHarness(
                publishOverride = Some(_ => IO.raiseError(boom)),
                monotonicTicks = List(5.millis, 47.millis)
              )
      resp <- h.handler.handle(
                WebhookRequest(
                  headers = Map("x-telegram-bot-api-secret-token" -> validSecret),
                  rawBody = rawPayload
                ),
                defaultTraceCtx
              )
      logs <- h.parsedLogs
      emfs <- h.parsedEmf
    yield
      assertEquals(resp, HttpResponse(500, "Internal Error"))
      assertEquals(
        logs,
        Vector(
          json"""{
            "timestamp": $expectedTimestamp,
            "level": "ERROR",
            "message": "Failed to publish update to SQS",
            "logger": $handlerLoggerName,
            "service": { "name": "lambda-ingest", "version": "v1.0.0" },
            "faas": { "invocation_id": $invocationId },
            "trace_id": ${defaultTraceCtx.traceId},
            "span_id": ${defaultTraceCtx.spanId},
            "attributes": { "chat_id": "42", "update_id": "500" },
            "error": { "type": ${boom.getClass.getName}, "message": "SQS throttled" }
          }"""
        )
      )
      assertEquals(
        emfs,
        Vector(
          json"""{
            "_aws": {
              "Timestamp": $fixedEpochMillis,
              "CloudWatchMetrics": [
                {
                  "Namespace": "BusInfoBot",
                  "Dimensions": [["Service", "Outcome"], ["Service"]],
                  "Metrics": [
                    { "Name": "WebhookRequests", "Unit": "Count" },
                    { "Name": "WebhookLatencyMs", "Unit": "Milliseconds" }
                  ]
                }
              ]
            },
            "level": "INFO",
            "Outcome": "error",
            "Service": "lambda-ingest",
            "WebhookRequests": 1.0,
            "WebhookLatencyMs": 42.0,
            "chat_id": "42",
            "span_id": ${defaultTraceCtx.spanId},
            "trace_id": ${defaultTraceCtx.traceId},
            "update_id": "500"
          }"""
        )
      )
  }
