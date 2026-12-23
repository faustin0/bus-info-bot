package dev.faustin0.bus.bot.ingest

import cats.effect.{ IO, Ref }
import munit.CatsEffectSuite

class WebhookHandlerSuite extends CatsEffectSuite:

  private val validSecret = "super-secret-telegram-token-123"

  final private case class RecordingLogger(
    warns: Ref[IO, List[String]],
    errors: Ref[IO, List[(String, Throwable)]]
  ) extends IngestLogger[IO]:

    override def warn(message: String): IO[Unit] =
      warns.update(_ :+ message)

    override def error(message: String, cause: Throwable): IO[Unit] =
      errors.update(_ :+ (message, cause))

  final private case class Harness(
    handler: WebhookHandler[IO],
    queue: Ref[IO, List[SqsMessage]],
    logger: RecordingLogger
  )

  private def makeHarness(
    publishOverride: Option[SqsMessage => IO[Unit]] = None
  ): IO[Harness] =
    for
      queue  <- Ref.of[IO, List[SqsMessage]](Nil)
      warns  <- Ref.of[IO, List[String]](Nil)
      errors <- Ref.of[IO, List[(String, Throwable)]](Nil)
      logger  = RecordingLogger(warns, errors)
      pub     = new SqsPublisher[IO]:
                  override def publish(msg: SqsMessage): IO[Unit] =
                    publishOverride match
                      case Some(fn) => fn(msg)
                      case None     => queue.update(_ :+ msg)
      handler = new WebhookHandler[IO](validSecret, pub, logger)
    yield Harness(handler, queue, logger)

  test("returns 403, logs warning without leaking secret, and does not publish when secret token header is missing") {
    val body = """{"update_id":101,"message":{"chat":{"id":42},"text":"303"}}"""
    for
      h         <- makeHarness()
      resp      <- h.handler.handle(WebhookRequest(headers = Map.empty, rawBody = body))
      published <- h.queue.get
      warns     <- h.logger.warns.get
      errors    <- h.logger.errors.get
    yield
      assertEquals(resp, HttpResponse(403, "Forbidden"))
      assertEquals(published, Nil)
      assertEquals(errors, Nil)
      assertEquals(warns.size, 1)
      assert(warns.head.contains("MissingHeader"))
      assert(!warns.head.contains(validSecret))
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
                       )
                     )
      respSameLen <- h.handler.handle(
                       WebhookRequest(
                         headers = Map("x-telegram-bot-api-secret-token" -> wrongSameLen),
                         rawBody = body
                       )
                     )
      published   <- h.queue.get
      warns       <- h.logger.warns.get
      errors      <- h.logger.errors.get
    yield
      assertEquals(respShort, HttpResponse(403, "Forbidden"))
      assertEquals(respSameLen, HttpResponse(403, "Forbidden"))
      assertEquals(published, Nil)
      assertEquals(errors, Nil)
      assertEquals(warns.size, 2)
      assert(warns(0).contains(s"TokenMismatch(5,${validSecret.length})"))
      assert(warns(1).contains(s"TokenMismatch(${wrongSameLen.length},${validSecret.length})"))
      assert(warns.forall(w => !w.contains(validSecret) && !w.contains(wrongSameLen) && !w.contains("wrong")))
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

  test("accepts mixed-case secret token header and publishes to SQS") {
    val body = """{"update_id":103,"message":{"chat":{"id":42},"text":"303"}}"""
    for
      h         <- makeHarness()
      resp      <- h.handler.handle(
                     WebhookRequest(
                       headers = Map("X-Telegram-Bot-Api-Secret-Token" -> validSecret),
                       rawBody = body
                     )
                   )
      published <- h.queue.get
    yield
      assertEquals(resp, HttpResponse(200, "OK"))
      assertEquals(published, List(SqsMessage(body = body, groupId = "42", deduplicationId = "103")))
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
    test(s"publishes valid $label payload with exact raw body, groupId, and deduplicationId") {
      for
        h         <- makeHarness()
        resp      <- h.handler.handle(
                       WebhookRequest(
                         headers = Map("x-telegram-bot-api-secret-token" -> validSecret),
                         rawBody = rawPayload
                       )
                     )
        published <- h.queue.get
      yield
        assertEquals(resp, HttpResponse(200, "OK"))
        assertEquals(
          published,
          List(SqsMessage(body = rawPayload, groupId = expectedGroupId, deduplicationId = expectedDedupId))
        )
    }
  }

  test("uses update-<update_id> as groupId for unknown update types without a chat id") {
    val rawPayload = """{"update_id":777,"poll":{"id":"poll-1","question":"Which bus?"}}"""
    for
      h         <- makeHarness()
      resp      <- h.handler.handle(
                     WebhookRequest(
                       headers = Map("x-telegram-bot-api-secret-token" -> validSecret),
                       rawBody = rawPayload
                     )
                   )
      published <- h.queue.get
    yield
      assertEquals(resp, HttpResponse(200, "OK"))
      assertEquals(
        published,
        List(SqsMessage(body = rawPayload, groupId = "update-777", deduplicationId = "777"))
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

  test("returns 200 Ignored and does not publish on malformed JSON") {
    for
      h         <- makeHarness()
      resp      <- h.handler.handle(
                     WebhookRequest(
                       headers = Map("x-telegram-bot-api-secret-token" -> validSecret),
                       rawBody = "{not-valid-json"
                     )
                   )
      published <- h.queue.get
      warns     <- h.logger.warns.get
    yield
      assertEquals(resp, HttpResponse(200, "Ignored"))
      assertEquals(published, Nil)
      assert(warns.nonEmpty)
  }

  test("returns 200 Ignored and does not publish when update_id is missing") {
    for
      h         <- makeHarness()
      resp      <- h.handler.handle(
                     WebhookRequest(
                       headers = Map("x-telegram-bot-api-secret-token" -> validSecret),
                       rawBody = """{"message":{"chat":{"id":42},"text":"hello"}}"""
                     )
                   )
      published <- h.queue.get
      warns     <- h.logger.warns.get
    yield
      assertEquals(resp, HttpResponse(200, "Ignored"))
      assertEquals(published, Nil)
      assert(warns.nonEmpty)
  }

  test("returns 500 Internal Error and logs error when SQS publish fails") {
    val rawPayload = """{"update_id":500,"message":{"chat":{"id":42},"text":"303"}}"""
    val boom       = new RuntimeException("SQS throttled")
    for
      h      <- makeHarness(publishOverride = Some(_ => IO.raiseError(boom)))
      resp   <- h.handler.handle(
                  WebhookRequest(
                    headers = Map("x-telegram-bot-api-secret-token" -> validSecret),
                    rawBody = rawPayload
                  )
                )
      errors <- h.logger.errors.get
    yield
      assertEquals(resp, HttpResponse(500, "Internal Error"))
      assertEquals(errors.size, 1)
      assertEquals(errors.head._2, boom)
  }
