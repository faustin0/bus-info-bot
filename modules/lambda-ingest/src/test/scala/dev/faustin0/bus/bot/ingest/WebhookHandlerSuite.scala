package dev.faustin0.bus.bot.ingest

import java.util.UUID

import scala.concurrent.duration.*

import cats.Applicative
import cats.effect.{ Clock, IO, Ref }
import cats.effect.std.UUIDGen
import dev.faustin0.bus.bot.observability.{
  CloudWatchEmfEmitter,
  CloudWatchLoggerFactory,
  LogLevel,
  LogSink,
  ServiceInfo,
  TraceContext
}
import io.circe.Json
import io.circe.parser.parse
import munit.CatsEffectSuite
import org.typelevel.log4cats.LoggerFactory

class WebhookHandlerSuite extends CatsEffectSuite:

  private val validSecret      = "super-secret-telegram-token-123"
  private val fixedEpochMillis = 1700000000456L
  private val invocationId     = "aws-req-001"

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

  private def makeDeterministicUUIDGen(uuids: List[UUID]): IO[UUIDGen[IO]] =
    Ref.of[IO, List[UUID]](uuids).map { ref =>
      new UUIDGen[IO]:
        override def randomUUID: IO[UUID] =
          ref.modify {
            case head :: tail => (tail, IO.pure(head))
            case Nil          => (Nil, IO.raiseError(new NoSuchElementException("No more deterministic UUIDs")))
          }.flatten
    }

  // Lightweight deterministic Clock[IO] avoids pulling in cats-effect-testkit just for fixed timestamps/latencies.
  private def makeDeterministicClock(monotonicTicks: List[FiniteDuration]): IO[Clock[IO]] =
    Ref.of[IO, List[FiniteDuration]](monotonicTicks).map { ref =>
      new Clock[IO]:
        override def applicative: Applicative[IO]  = Applicative[IO]
        override def realTime: IO[FiniteDuration]  = IO.pure(fixedEpochMillis.millis)
        override def monotonic: IO[FiniteDuration] =
          ref.modify {
            case head :: tail => (tail, head)
            case Nil          => (Nil, Duration.Zero)
          }
    }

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
      given UUIDGen[IO]      <- makeDeterministicUUIDGen(uuids)
      given Clock[IO]        <- makeDeterministicClock(monotonicTicks)
      logSink: LogSink[IO]    = line => logLines.update(_ :+ line)
      emfSink: LogSink[IO]    = line => emfLines.update(_ :+ line)
      given LoggerFactory[IO] = CloudWatchLoggerFactory.make[IO](
                                  service = ServiceInfo("lambda-ingest", Some("v1.0.0")),
                                  sink = logSink,
                                  minLevel = LogLevel.Info,
                                  baseCtx = Map(
                                    "invocation_id" -> invocationId,
                                    "trace_id"      -> traceCtx.traceId,
                                    "span_id"       -> traceCtx.spanId
                                  )
                                )
      emfEmitter              = CloudWatchEmfEmitter.make[IO](emfSink)
      pub                     = new SqsPublisher[IO]:
                                  override def publish(msg: SqsMessage): IO[Unit] =
                                    publishOverride match
                                      case Some(fn) => fn(msg)
                                      case None     => queue.update(_ :+ msg)
      handler                 = new WebhookHandler[IO](validSecret, pub, emfEmitter)
    yield Harness(handler, queue, logLines, emfLines)

  test(
    "returns 403, emits WARN structured log and Unauthorized EMF metric without leaking secret when header missing"
  ) {
    val body = """{"update_id":101,"message":{"chat":{"id":42},"text":"303"}}"""
    for
      h         <- makeHarness()
      resp      <- h.handler.handle(WebhookRequest(headers = Map.empty, rawBody = body), defaultTraceCtx)
      published <- h.queue.get
      rawLogs   <- h.logLines.get
      logs      <- h.parsedLogs
      emfs      <- h.parsedEmf
    yield
      assertEquals(resp, HttpResponse(403, "Forbidden"))
      assertEquals(published, Nil)
      assertEquals(logs.size, 1)
      assert(!rawLogs.head.contains(validSecret))

      val logCursor = logs.head.hcursor
      assertEquals(logCursor.get[String]("level"), Right("WARN"))
      assertEquals(logCursor.get[String]("message"), Right("Unauthorized webhook request"))
      assertEquals(logCursor.get[String]("trace_id"), Right(defaultTraceCtx.traceId))
      assertEquals(logCursor.get[String]("span_id"), Right(defaultTraceCtx.spanId))
      assertEquals(logCursor.downField("faas").get[String]("invocation_id"), Right(invocationId))
      assertEquals(logCursor.downField("attributes").get[String]("reason"), Right("missing_header"))

      assertEquals(emfs.size, 1)
      val emfCursor = emfs.head.hcursor
      assertEquals(emfCursor.get[String]("Service"), Right("lambda-ingest"))
      assertEquals(emfCursor.get[String]("Outcome"), Right("unauthorized"))
      assertEquals(emfCursor.get[Double]("WebhookRequests"), Right(1.0))
      assert(emfCursor.downField("SqsPublishLatencyMs").failed)
  }

  test("returns 403, logs warning without leaking tokens, and does not publish when secret token header is wrong") {
    val body         = """{"update_id":102,"message":{"chat":{"id":42},"text":"303"}}"""
    val wrongSameLen = "super-secret-telegram-token-999"
    for
      h           <- makeHarness()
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
      assertEquals(logs.size, 2)
      assertEquals(emfs.size, 2)
      assert(logs.forall(_.hcursor.get[String]("level") == Right("WARN")))
      assert(logs.forall(_.hcursor.downField("attributes").get[String]("reason") == Right("token_mismatch")))
      assert(rawLogs.forall(w => !w.contains(validSecret) && !w.contains(wrongSameLen) && !w.contains("wrong")))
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
      given UUIDGen[IO] <- makeDeterministicUUIDGen(List(uuid1))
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

      val expectedChildTraceparent = "00-99887766554433221100ffeeddccbbaa-abcdef0123456789-01"
      assertEquals(
        published,
        List(
          SqsMessage(
            body = body,
            groupId = "42",
            deduplicationId = "103",
            traceparent = expectedChildTraceparent
          )
        )
      )

      assertEquals(logs.size, 1)
      val logCursor = logs.head.hcursor
      assertEquals(logCursor.get[String]("level"), Right("INFO"))
      assertEquals(logCursor.get[String]("message"), Right("Update forwarded to SQS"))
      assertEquals(logCursor.get[String]("trace_id"), Right(incomingCtx.traceId))
      assertEquals(logCursor.get[String]("span_id"), Right(incomingCtx.spanId))
      assertEquals(logCursor.downField("attributes").get[String]("update_id"), Right("103"))
      assertEquals(logCursor.downField("attributes").get[String]("chat_id"), Right("42"))

      assertEquals(emfs.size, 1)
      val emfCursor = emfs.head.hcursor
      assertEquals(emfCursor.get[String]("Service"), Right("lambda-ingest"))
      assertEquals(emfCursor.get[String]("Outcome"), Right("accepted"))
      assertEquals(emfCursor.get[Double]("WebhookRequests"), Right(1.0))
      assertEquals(emfCursor.get[Double]("SqsPublishLatencyMs"), Right(18.5))
      assertEquals(emfCursor.get[String]("trace_id"), Right(incomingCtx.traceId))
      assertEquals(emfCursor.get[String]("span_id"), Right(incomingCtx.spanId))
      assertEquals(emfCursor.get[String]("update_id"), Right("103"))
      assertEquals(emfCursor.get[String]("chat_id"), Right("42"))
      assertEquals(
        emfCursor.downField("_aws").downField("CloudWatchMetrics").downArray.get[List[List[String]]]("Dimensions"),
        Right(List(List("Service", "Outcome"), List("Service")))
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
      assertEquals(logs.head.hcursor.downField("attributes").get[String]("update_id"), Right("777"))
      assert(logs.head.hcursor.downField("attributes").downField("chat_id").failed)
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
      h         <- makeHarness()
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

      assertEquals(emfs.size, 1)
      assertEquals(emfs.head.hcursor.get[String]("Outcome"), Right("ignored"))
      assertEquals(emfs.head.hcursor.get[Double]("WebhookRequests"), Right(1.0))
      assert(emfs.head.hcursor.downField("SqsPublishLatencyMs").failed)
  }

  test("returns 200 Ignored, logs WARN with missing_update_id, and emits Ignored EMF metric when update_id missing") {
    for
      h         <- makeHarness()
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
      assertEquals(logs.size, 1)
      assertEquals(logs.head.hcursor.get[String]("level"), Right("WARN"))
      assertEquals(logs.head.hcursor.downField("attributes").get[String]("reason"), Right("missing_update_id"))
      assertEquals(emfs.size, 1)
      assertEquals(emfs.head.hcursor.get[String]("Outcome"), Right("ignored"))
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
      assertEquals(logs.size, 1)
      val logCursor = logs.head.hcursor
      assertEquals(logCursor.get[String]("level"), Right("ERROR"))
      assertEquals(logCursor.get[String]("message"), Right("Failed to publish update to SQS"))
      assertEquals(logCursor.downField("attributes").get[String]("update_id"), Right("500"))
      assertEquals(logCursor.downField("attributes").get[String]("chat_id"), Right("42"))
      assertEquals(logCursor.downField("error").get[String]("type"), Right(boom.getClass.getName))
      assertEquals(logCursor.downField("error").get[String]("message"), Right("SQS throttled"))

      assertEquals(emfs.size, 1)
      val emfCursor = emfs.head.hcursor
      assertEquals(emfCursor.get[String]("Service"), Right("lambda-ingest"))
      assertEquals(emfCursor.get[String]("Outcome"), Right("error"))
      assertEquals(emfCursor.get[Double]("WebhookRequests"), Right(1.0))
      assertEquals(emfCursor.get[Double]("SqsPublishLatencyMs"), Right(42.0))
  }
