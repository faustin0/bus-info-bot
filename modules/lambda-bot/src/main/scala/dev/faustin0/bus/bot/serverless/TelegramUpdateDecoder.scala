package dev.faustin0.bus.bot.serverless

import cats.syntax.all.*
import io.circe.Decoder
import io.circe.derivation.{ Configuration, ConfiguredDecoder }
import io.circe.parser.parse as parseJson

object TelegramUpdateDecoder:

  private given Configuration         = Configuration.default.withSnakeCaseMemberNames
  private given Decoder[ChatId]       = Decoder.decodeLong.map(ChatId.apply)
  private given Decoder[MessageId]    = Decoder.decodeLong.map(MessageId.apply)
  private given Decoder[TelegramChat] = ConfiguredDecoder.derived

  final private case class MessageEnvelope(
    messageId: MessageId,
    chat: TelegramChat,
    date: Long,
    text: Option[String]
  ) derives ConfiguredDecoder:

    def meta: MessageMeta =
      MessageMeta(messageId = messageId, chat = chat, date = date)

  final private case class UpdateEnvelope(
    updateId: Long,
    message: Option[MessageEnvelope]
  ) derives ConfiguredDecoder:

    def toDomain: IncomingUpdate =
      message
        .flatMap(m => m.text.flatMap(MessageText.from).map(m.meta -> _))
        .fold(IncomingUpdate.Unsupported(updateId)) { case (meta, text) =>
          IncomingUpdate.TextMessage(updateId = updateId, meta = meta, text = text)
        }

  def parse(rawBody: String): Either[UpdateParseError, IncomingUpdate] =
    parseJson(rawBody) match
      case Left(pf)    => Left(UpdateParseError.InvalidJson(pf))
      case Right(json) =>
        Decoder[UpdateEnvelope]
          .decodeAccumulating(json.hcursor)
          .map(_.toDomain)
          .toEither
          .leftMap(UpdateParseError.InvalidUpdate.apply)
