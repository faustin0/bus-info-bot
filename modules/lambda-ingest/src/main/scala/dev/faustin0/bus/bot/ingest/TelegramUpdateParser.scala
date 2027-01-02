package dev.faustin0.bus.bot.ingest

import cats.syntax.all.*
import io.circe.{ ACursor, Decoder }
import io.circe.derivation.{ Configuration, ConfiguredDecoder }
import io.circe.parser.parse as parseJson

object TelegramUpdateParser:

  private given Configuration = Configuration.default.withSnakeCaseMemberNames

  private object WireTypes:

    // Best-effort optional field: missing, null, or unexpected nested shapes degrade to None so
    // valid `update_id` payloads are still parsed even when optional chat metadata is irregular.
    opaque type Lenient[+A] = Option[A]

    object Lenient:

      given [A](using d: Decoder[A]): Decoder[Lenient[A]] =
        Decoder.withReattempt { (c: ACursor) =>
          Decoder.decodeOption(using d).tryDecode(c).orElse(Right(None))
        }

      extension [A](value: Lenient[A]) def toOption: Option[A] = value

    opaque type EntityId = String

    object EntityId:

      given Decoder[EntityId] =
        Decoder.decodeLong.map(_.toString).or(Decoder.decodeString.ensure(_.nonEmpty, "empty id"))

      extension (id: EntityId) def value: String = id

  import WireTypes.{ EntityId, Lenient }

  final private case class EntityRef(id: Lenient[EntityId]) derives ConfiguredDecoder:
    def idValue: Option[String] = id.toOption.map(_.value)

  final private case class ChatScoped(chat: Lenient[EntityRef]) derives ConfiguredDecoder:
    def chatId: Option[String] = chat.toOption.flatMap(_.idValue)

  final private case class FromScoped(from: Lenient[EntityRef]) derives ConfiguredDecoder:
    def fromId: Option[String] = from.toOption.flatMap(_.idValue)

  final private case class CallbackQuery(
    message: Lenient[ChatScoped],
    from: Lenient[EntityRef]
  ) derives ConfiguredDecoder:
    def messageChatId: Option[String] = message.toOption.flatMap(_.chatId)
    def fromId: Option[String]        = from.toOption.flatMap(_.idValue)

  final private case class UpdateEnvelope(
    updateId: Long,
    message: Lenient[ChatScoped],
    editedMessage: Lenient[ChatScoped],
    callbackQuery: Lenient[CallbackQuery],
    myChatMember: Lenient[ChatScoped],
    channelPost: Lenient[ChatScoped],
    editedChannelPost: Lenient[ChatScoped],
    inlineQuery: Lenient[FromScoped]
  ) derives ConfiguredDecoder:

    def toMeta: TelegramMeta =
      val extractedChatId = List(
        message.toOption.flatMap(_.chatId),
        editedMessage.toOption.flatMap(_.chatId),
        callbackQuery.toOption.flatMap(_.messageChatId),
        myChatMember.toOption.flatMap(_.chatId),
        channelPost.toOption.flatMap(_.chatId),
        editedChannelPost.toOption.flatMap(_.chatId),
        inlineQuery.toOption.flatMap(_.fromId),
        callbackQuery.toOption.flatMap(_.fromId)
      ).foldK
      TelegramMeta(updateId = updateId, chatId = extractedChatId)

  def parse(rawBody: String): Either[ParseError, TelegramMeta] =
    parseJson(rawBody) match
      case Left(pf)    => Left(ParseError.InvalidJson(pf))
      case Right(json) =>
        Decoder[UpdateEnvelope]
          .decodeAccumulating(json.hcursor)
          .map(_.toMeta)
          .toEither
          .leftMap(ParseError.InvalidUpdate.apply)
