package dev.faustin0.bus.bot.serverless

import cats.data.NonEmptyList
import cats.syntax.all.*
import io.circe.{ Error, ParsingFailure }
import org.http4s.Uri

opaque type BotToken = String

object BotToken:

  def from(raw: String): Option[BotToken] =
    val trimmed = raw.trim
    Option.when(
      trimmed.nonEmpty &&
        !trimmed.exists(c => c.isWhitespace || c.isControl || c == '/' || c == '?' || c == '#')
    )(trimmed)

  extension (token: BotToken)

    def endpointUri(baseUri: Uri, method: String): Uri =
      baseUri / s"bot$token" / method

    def scrub(text: String): String =
      val idx   = token.indexOf(':')
      val step1 = text.replace(token, "<redacted-bot-token>")
      if idx > 0 && idx + 1 < token.length then
        val id     = token.substring(0, idx)
        val secret = token.substring(idx + 1)
        val step2  = step1
          .replace(s"$id%3A$secret", "<redacted-bot-token>")
          .replace(s"$id%3a$secret", "<redacted-bot-token>")
        if secret.length >= 4 then step2.replace(secret, "<redacted-bot-secret>") else step2
      else step1

opaque type ChatId = Long

object ChatId:
  def apply(value: Long): ChatId = value

  extension (id: ChatId) def value: Long = id

opaque type MessageId = Long

object MessageId:
  def apply(value: Long): MessageId = value

  extension (id: MessageId) def value: Long = id

opaque type MessageText = String

object MessageText:

  val MaxTelegramLength: Int = 4096

  def from(raw: String): Option[MessageText] =
    Option.when(raw.trim.nonEmpty)(raw)

  extension (text: MessageText)
    def value: String = text

    def appendFooter(footer: String): MessageText =
      val trimmedFooter = footer.trim
      if trimmedFooter.isEmpty then text.take(MaxTelegramLength)
      else
        val suffix = s"\n\n$trimmedFooter"
        if text.length + suffix.length <= MaxTelegramLength then s"$text$suffix"
        else
          val maxBodyLen = math.max(1, MaxTelegramLength - suffix.length - 1)
          s"${text.take(maxBodyLen)}…$suffix".take(MaxTelegramLength)

enum BotOutcome(val value: String):
  case Replied extends BotOutcome("replied")
  case Ignored extends BotOutcome("ignored")
  case Error   extends BotOutcome("error")

final case class TelegramChat(id: ChatId)

/** Common Telegram `Message` metadata (`date` is Unix time in epoch seconds). */
final case class MessageMeta(
  messageId: MessageId,
  chat: TelegramChat,
  date: Long
)

enum IncomingUpdate:

  case TextMessage(
    updateId: Long,
    meta: MessageMeta,
    text: MessageText
  )

  case Unsupported(updateId: Long)

enum UpdateParseError(detail: String, cause: Throwable) extends RuntimeException(detail, cause):

  case InvalidJson(parsingFailure: ParsingFailure) extends UpdateParseError(parsingFailure.show, parsingFailure)

  case InvalidUpdate(failures: NonEmptyList[Error])
      extends UpdateParseError(failures.map(_.show).toList.mkString("; "), failures.head)

final case class SendMessageRequest(
  chatId: ChatId,
  text: MessageText,
  replyToMessageId: Option[MessageId] = None
)

enum TelegramSendError(detail: String, cause: Throwable = null) extends RuntimeException(detail, cause):

  case PermanentClientError(statusCode: Int, description: String)
      extends TelegramSendError(s"Telegram permanent client error ($statusCode): $description")

  case Unauthorized(description: String) extends TelegramSendError(s"Telegram unauthorized (401): $description")

  case TransientApiError(
    statusCode: Int,
    description: String,
    retryAfterSeconds: Option[Int],
    underlying: Option[Throwable] = None
  ) extends TelegramSendError(
        s"Telegram transient API error ($statusCode): $description" +
          retryAfterSeconds.fold("")(seconds => s" (retry_after=${seconds}s)"),
        underlying.orNull
      )

  case TransportFailure(redactedMessage: String, underlying: Option[Throwable] = None)
      extends TelegramSendError(s"Telegram transport failure: $redactedMessage", underlying.orNull)
