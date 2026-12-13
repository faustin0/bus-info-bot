package dev.faustin0.bus.bot.ingest

import io.circe.{ Decoder, Encoder, Json }

final case class SqsMessage(
  body: String,
  groupId: String,
  deduplicationId: String
)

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
  headers: Map[String, String],
  body: Option[String],
  isBase64Encoded: Boolean
)

object LambdaUrlEvent:

  given Decoder[LambdaUrlEvent] = Decoder.instance { cursor =>
    for
      headers         <- cursor.downField("headers").as[Option[Map[String, String]]].map(_.getOrElse(Map.empty))
      body            <- cursor.downField("body").as[Option[String]]
      isBase64Encoded <- cursor.downField("isBase64Encoded").as[Option[Boolean]].map(_.getOrElse(false))
    yield LambdaUrlEvent(
      headers = headers,
      body = body,
      isBase64Encoded = isBase64Encoded
    )
  }

final case class TelegramMeta(
  updateId: Long,
  chatId: String
)

enum ParseError:
  case InvalidJson(message: String)
  case MissingUpdateId
