package dev.faustin0.bus.bot.ingest

import cats.data.NonEmptyList
import cats.syntax.all.*
import io.circe.{ Decoder, DecodingFailure, Encoder, Json, ParsingFailure }
import io.circe.derivation.{ Configuration, ConfiguredDecoder }

opaque type WebhookSecret = String

object WebhookSecret:

  def from(raw: String): Option[WebhookSecret] =
    val trimmed = raw.trim
    Option.when(trimmed.nonEmpty)(trimmed)

  extension (secret: WebhookSecret) def value: String = secret

final case class SqsMessage(
  body: String,
  groupId: String,
  deduplicationId: String,
  traceparent: String
)

enum WebhookOutcome(val value: String):
  case Accepted     extends WebhookOutcome("accepted")
  case Ignored      extends WebhookOutcome("ignored")
  case Unauthorized extends WebhookOutcome("unauthorized")
  case Error        extends WebhookOutcome("error")

final case class WebhookRequest(
  headers: Map[String, String],
  rawBody: String
)

final case class HttpResponse(
  statusCode: Int,
  body: String
)

object HttpResponse:

  given Encoder[HttpResponse] = Encoder.instance { resp =>
    Json.obj(
      "statusCode" -> Json.fromInt(resp.statusCode),
      "headers"    -> Json.obj("content-type" -> Json.fromString("text/plain; charset=utf-8")),
      "body"       -> Json.fromString(resp.body)
    )
  }

final case class LambdaUrlEvent(
  headers: Map[String, String] = Map.empty,
  body: Option[String],
  isBase64Encoded: Boolean = false
)

object LambdaUrlEvent:

  private given Configuration = Configuration.default.withDefaults

  given Decoder[LambdaUrlEvent] = ConfiguredDecoder.derived

final case class TelegramMeta(
  updateId: Long,
  chatId: Option[String]
)

enum SecretVerificationError:
  case MissingHeader
  case TokenMismatch(providedLength: Int, expectedLength: Int)

enum ParseError(detail: String, cause: Throwable) extends RuntimeException(detail, cause):

  case InvalidJson(parsingFailure: ParsingFailure) extends ParseError(parsingFailure.show, parsingFailure)

  case InvalidUpdate(failures: NonEmptyList[DecodingFailure])
      extends ParseError(failures.map(_.show).toList.mkString("; "), failures.head)
