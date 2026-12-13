package dev.faustin0.bus.bot.ingest

import io.circe.Error
import io.circe.parser.decode
import io.circe.syntax.*

object LambdaEventCodec:

  def decodeRequest(
    eventJson: String,
    decodeBase64: String => String
  ): Either[Error, WebhookRequest] =
    decode[LambdaUrlEvent](eventJson).map { event =>
      val rawBody = event.body match
        case Some(value) if event.isBase64Encoded => decodeBase64(value)
        case Some(value)                          => value
        case None                                 => ""
      WebhookRequest(headers = event.headers, rawBody = rawBody)
    }

  def encodeResponse(response: HttpResponse): String =
    response.asJson.noSpaces
