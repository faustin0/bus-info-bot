package dev.faustin0.bus.bot.serverless

import cats.syntax.all.*
import io.circe.{ Decoder, DecodingFailure, ParsingFailure }
import io.circe.parser.decode

object TelegramUpdateDecoder:

  private val textMessageDecoder: Decoder[IncomingUpdate] =
    (
      Decoder[Long].at("update_id"),
      Decoder[Long].map(ChatId.apply).at("id").at("chat").at("message"),
      Decoder[Long].map(MessageId.apply).at("message_id").at("message"),
      Decoder[Long].at("date").at("message"),
      Decoder[String]
        .emap(raw => MessageText.from(raw).toRight("empty message text"))
        .at("text")
        .at("message")
    ).mapN(IncomingUpdate.TextMessage.apply)

  private val unsupportedUpdateDecoder: Decoder[IncomingUpdate] =
    Decoder[Long].at("update_id").map(IncomingUpdate.Unsupported.apply)

  private given Decoder[IncomingUpdate] =
    textMessageDecoder.or(unsupportedUpdateDecoder)

  def parse(rawBody: String): Either[UpdateParseError, IncomingUpdate] =
    decode[IncomingUpdate](rawBody).leftMap {
      case _: ParsingFailure  => UpdateParseError.InvalidJson
      case _: DecodingFailure => UpdateParseError.InvalidUpdate
    }
