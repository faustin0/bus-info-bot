package dev.faustin0.bus.bot.ingest

import io.circe.{ ACursor, HCursor }
import io.circe.parser.parse as parseJson

object TelegramUpdateParser:

  private val chatIdPaths: List[List[String]] = List(
    List("message", "chat", "id"),
    List("edited_message", "chat", "id"),
    List("callback_query", "message", "chat", "id"),
    List("my_chat_member", "chat", "id"),
    List("channel_post", "chat", "id"),
    List("edited_channel_post", "chat", "id"),
    List("inline_query", "from", "id"),
    List("callback_query", "from", "id")
  )

  def parse(rawBody: String): Either[ParseError, TelegramMeta] =
    for
      json     <- parseJson(rawBody).left.map(err => ParseError.InvalidJson(err.message))
      cursor    = json.hcursor
      updateId <- cursor.downField("update_id").as[Long].left.map(_ => ParseError.MissingUpdateId)
      chatId    = extractChatId(cursor).getOrElse(s"fallback-$updateId")
    yield TelegramMeta(updateId = updateId, chatId = chatId)

  private def extractChatId(cursor: HCursor): Option[String] =
    chatIdPaths.iterator
      .map(path => extractId(cursor, path))
      .collectFirst { case Some(id) => id }

  private def extractId(cursor: HCursor, path: List[String]): Option[String] =
    val target = path.foldLeft[ACursor](cursor)((acc, field) => acc.downField(field))
    target
      .as[Long]
      .map(_.toString)
      .toOption
      .orElse(target.as[String].toOption.filter(_.nonEmpty))
