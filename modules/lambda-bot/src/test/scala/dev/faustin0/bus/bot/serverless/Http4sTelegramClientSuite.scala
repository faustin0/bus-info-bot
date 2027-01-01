package dev.faustin0.bus.bot.serverless

import java.util.concurrent.TimeoutException

import scala.util.control.NoStackTrace

import cats.effect.{ IO, Ref }
import dev.faustin0.bus.bot.observability.TraceContext
import io.circe.Json
import io.circe.literal.*
import io.circe.parser.parse
import munit.CatsEffectSuite
import org.http4s.{ HttpApp, Method, Request, Response, Status }
import org.http4s.circe.jsonEncoder
import org.http4s.client.Client
import org.typelevel.ci.*

class Http4sTelegramClientSuite extends CatsEffectSuite:

  private val rawToken  = "123456789:AAFakeSecretTokenValue_999"
  private val botToken  = BotToken.from(rawToken).getOrElse(fail("Expected valid BotToken"))
  private val validText = MessageText.from("303 28\n\n⏱ e2e: 120 ms").getOrElse(fail("Expected valid MessageText"))

  private val traceCtx =
    TraceContext
      .of("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", "01")
      .getOrElse(fail("Expected valid TraceContext"))

  private def stubClient(handler: Request[IO] => IO[Response[IO]]): TelegramClient[IO] =
    Http4sTelegramClient.make[IO](Client.fromHttpApp(HttpApp(handler)), botToken)

  test("BotToken.from rejects invalid inputs and prevents raw String misuse at compile time") {
    assertEquals(BotToken.from(""), None)
    assertEquals(BotToken.from("   "), None)
    assertEquals(BotToken.from("123:abc/def"), None)
    assertEquals(BotToken.from("123:abc?x=1"), None)
    assertEquals(BotToken.from("123:abc def"), None)
    assert(compileErrors("""Http4sTelegramClient.make[IO](???, "raw-token")""").nonEmpty)
  }

  test("posts sendMessage JSON payload with traceparent header and succeeds on 200 ok=true") {
    for
      captured <- Ref.of[IO, Option[(Method, String, Option[String], Either[io.circe.ParsingFailure, Json])]](None)
      client    = stubClient { req =>
                    req.bodyText.compile.string.flatMap { body =>
                      val tp = req.headers.get(ci"traceparent").map(_.head.value)
                      captured
                        .set(Some((req.method, req.uri.renderString, tp, parse(body))))
                        .as(Response[IO](Status.Ok).withEntity(json"""{"ok":true,"result":{"message_id":77}}"""))
                    }
                  }
      _        <- client.sendMessage(SendMessageRequest(ChatId(42L), validText, Some(MessageId(10L))), traceCtx)
      recorded <- captured.get
    yield recorded match
      case None                                => fail("Expected HTTP request to be captured")
      case Some((method, uri, tp, parsedBody)) =>
        assertEquals(method, Method.POST)
        assertEquals(uri, s"https://api.telegram.org/bot$rawToken/sendMessage")
        assertEquals(tp, Some(traceCtx.toTraceparent))
        assertEquals(
          parsedBody,
          Right(
            json"""{
              "chat_id": 42,
              "text": "303 28\n\n⏱ e2e: 120 ms",
              "reply_parameters": {
                "message_id": 10,
                "allow_sending_without_reply": true
              }
            }"""
          )
        )
  }

  test("omits reply_parameters when replyToMessageId is None") {
    for
      captured <- Ref.of[IO, Option[Either[io.circe.ParsingFailure, Json]]](None)
      client    = stubClient { req =>
                    req.bodyText.compile.string.flatMap { body =>
                      captured
                        .set(Some(parse(body)))
                        .as(Response[IO](Status.Ok).withEntity(json"""{"ok":true,"result":{"message_id":78}}"""))
                    }
                  }
      _        <- client.sendMessage(SendMessageRequest(ChatId(42L), validText), traceCtx)
      recorded <- captured.get
    yield assertEquals(
      recorded,
      Some(
        Right(
          json"""{
            "chat_id": 42,
            "text": "303 28\n\n⏱ e2e: 120 ms"
          }"""
        )
      )
    )
  }

  test("classifies 404, 408, 429 (with retry_after), and 5xx responses as TransientApiError") {
    val client404 = stubClient { _ =>
      IO.pure(
        Response[IO](Status.NotFound).withEntity(
          json"""{"ok":false,"error_code":404,"description":"Not Found"}"""
        )
      )
    }
    val client408 = stubClient { _ =>
      IO.pure(
        Response[IO](Status.RequestTimeout).withEntity(
          json"""{"ok":false,"error_code":408,"description":"Request Timeout"}"""
        )
      )
    }
    val client429 = stubClient { _ =>
      IO.pure(
        Response[IO](Status.TooManyRequests).withEntity(
          json"""{"ok":false,"error_code":429,"description":"Too Many Requests","parameters":{"retry_after":5}}"""
        )
      )
    }
    val client502 = stubClient { _ =>
      IO.pure(Response[IO](Status.BadGateway).withEntity("upstream error"))
    }

    for
      err404 <- client404.sendMessage(SendMessageRequest(ChatId(42L), validText), traceCtx).attempt
      err408 <- client408.sendMessage(SendMessageRequest(ChatId(42L), validText), traceCtx).attempt
      err429 <- client429.sendMessage(SendMessageRequest(ChatId(42L), validText), traceCtx).attempt
      err502 <- client502.sendMessage(SendMessageRequest(ChatId(42L), validText), traceCtx).attempt
    yield
      assertEquals(err404, Left(TelegramSendError.TransientApiError(404, "Not Found", None)))
      assertEquals(err408, Left(TelegramSendError.TransientApiError(408, "Request Timeout", None)))
      assertEquals(err429, Left(TelegramSendError.TransientApiError(429, "Too Many Requests", Some(5))))
      assertEquals(err502, Left(TelegramSendError.TransientApiError(502, "HTTP 502", None)))
  }

  test("classifies 401 as Unauthorized and 403/400 as PermanentClientError") {
    val client401 = stubClient { _ =>
      IO.pure(
        Response[IO](Status.Unauthorized).withEntity(
          json"""{"ok":false,"error_code":401,"description":"Unauthorized"}"""
        )
      )
    }
    val client403 = stubClient { _ =>
      IO.pure(
        Response[IO](Status.Forbidden).withEntity(
          json"""{"ok":false,"error_code":403,"description":"Forbidden: bot was blocked by the user"}"""
        )
      )
    }
    val client400 = stubClient { _ =>
      IO.pure(
        Response[IO](Status.BadRequest).withEntity(
          json"""{"ok":false,"error_code":400,"description":"Bad Request: chat not found"}"""
        )
      )
    }

    for
      err401 <- client401.sendMessage(SendMessageRequest(ChatId(42L), validText), traceCtx).attempt
      err403 <- client403.sendMessage(SendMessageRequest(ChatId(42L), validText), traceCtx).attempt
      err400 <- client400.sendMessage(SendMessageRequest(ChatId(42L), validText), traceCtx).attempt
    yield
      assertEquals(err401, Left(TelegramSendError.Unauthorized("Unauthorized")))
      assertEquals(
        err403,
        Left(TelegramSendError.PermanentClientError(403, "Forbidden: bot was blocked by the user"))
      )
      assertEquals(err400, Left(TelegramSendError.PermanentClientError(400, "Bad Request: chat not found")))
  }

  test("classifies HTTP 200 with ok=false or malformed JSON as TransientApiError") {
    val clientOkFalse   = stubClient { _ =>
      IO.pure(Response[IO](Status.Ok).withEntity(json"""{"ok":false,"description":"Unexpected failure"}"""))
    }
    val clientMalformed = stubClient { _ =>
      IO.pure(Response[IO](Status.Ok).withEntity("not-json"))
    }

    for
      errFalse     <- clientOkFalse.sendMessage(SendMessageRequest(ChatId(42L), validText), traceCtx).attempt
      errMalformed <- clientMalformed.sendMessage(SendMessageRequest(ChatId(42L), validText), traceCtx).attempt
    yield
      assertEquals(errFalse, Left(TelegramSendError.TransientApiError(200, "Unexpected failure", None)))
      errMalformed match
        case Left(
              err @ TelegramSendError.TransientApiError(200, "Malformed Telegram API response", None, Some(cause))
            ) =>
          assert(err.getStackTrace.nonEmpty, "TransientApiError must carry call-site stack trace")
          assertEquals(err.getCause, cause)
          assert(cause.getMessage.nonEmpty, "Underlying parse failure diagnostic must be preserved")
        case other =>
          fail(s"Expected TransientApiError with preserved decode cause, got: $other")
  }

  test("scrubs bot token from exception messages while preserving full stack traces and causes") {
    import Http4sTelegramClient.scrubMessages

    val encodedUpper = rawToken.replace(":", "%3A")
    val encodedLower = rawToken.replace(":", "%3a")
    val rootCause    = new IllegalStateException(s"socket closed for $encodedLower")
    val suppressed   = new RuntimeException(s"suppressed $rawToken")
    val timeoutErr   = new TimeoutException(
      s"Request to https://api.telegram.org/bot$rawToken/sendMessage ($encodedUpper) timed out after 4 seconds"
    )
    timeoutErr.initCause(rootCause)
    timeoutErr.addSuppressed(suppressed)

    val failingNet  = stubClient(_ => IO.raiseError(timeoutErr))
    val failingHttp = stubClient { _ =>
      IO.pure(
        Response[IO](Status.BadGateway).withEntity(
          json"""{"ok":false,"error_code":502,"description":${s"Upstream failed for bot$rawToken"}}"""
        )
      )
    }

    for
      netRes  <- failingNet.sendMessage(SendMessageRequest(ChatId(42L), validText), traceCtx).attempt
      httpRes <- failingHttp.sendMessage(SendMessageRequest(ChatId(42L), validText), traceCtx).attempt
    yield
      netRes match
        case Left(err @ TelegramSendError.TransportFailure(msg, Some(cause))) =>
          assert(!msg.contains(rawToken), s"Raw token leaked in error: $msg")
          assert(!msg.contains(encodedUpper), s"URL-encoded token leaked in error: $msg")
          assert(!msg.contains("AAFakeSecretTokenValue_999"), s"Token secret part leaked in error: $msg")
          assert(!err.getMessage.contains(rawToken))
          assert(msg.contains("<redacted-bot-token>"))

          assertEquals(err.getCause, cause)
          assertEquals(cause.getStackTrace.toList, timeoutErr.getStackTrace.toList)
          assert(!cause.getMessage.contains(rawToken))
          assert(!cause.getMessage.contains(encodedUpper))
          assert(!cause.getMessage.contains("AAFakeSecretTokenValue_999"))
          assert(cause.getMessage.contains("TimeoutException"))

          val nested = Option(cause.getCause).getOrElse(fail("Expected nested root cause to be preserved"))
          assertEquals(nested.getStackTrace.toList, rootCause.getStackTrace.toList)
          assert(!nested.getMessage.contains(encodedLower))
          assert(!nested.getMessage.contains("AAFakeSecretTokenValue_999"))
          assert(nested.getMessage.contains("<redacted-bot-token>"))
          assert(nested.getMessage.contains("IllegalStateException"))

          val scrubbedSuppressed = cause.getSuppressed.toList
          assertEquals(scrubbedSuppressed.size, 1)
          assert(!scrubbedSuppressed.head.getMessage.contains(rawToken))
          assert(!scrubbedSuppressed.head.getMessage.contains("AAFakeSecretTokenValue_999"))
          assert(scrubbedSuppressed.head.getMessage.contains("<redacted-bot-token>"))
        case other                                                            =>
          fail(s"Expected TransportFailure with preserved cause, got: $other")

      httpRes match
        case Left(TelegramSendError.TransientApiError(502, desc, None, None)) =>
          assert(!desc.contains(rawToken), s"Raw token leaked in HTTP error: $desc")
          assert(!desc.contains("AAFakeSecretTokenValue_999"))
          assert(desc.contains("<redacted-bot-token>"))
        case other                                                            =>
          fail(s"Expected TransientApiError(502), got: $other")

      val stackless = new RuntimeException(s"stackless $rawToken") with NoStackTrace
      val scrubbed  = stackless.scrubMessages(botToken.scrub)
      assertEquals(scrubbed.getStackTrace.toList, Nil)
      assert(!scrubbed.getMessage.contains(rawToken))
      assert(scrubbed.getMessage.contains("<redacted-bot-token>"))
  }
