package dev.faustin0.bus.bot.ingest

import cats.data.NonEmptyList
import cats.syntax.all.*
import io.circe.{ Decoder, DecodingFailure, ParsingFailure }
import io.circe.parser.decode

object TelegramUpdateParser:

  private val entityId: Decoder[String] =
    Decoder[Long].map(_.toString).or(Decoder[String].ensure(_.nonEmpty, "empty id"))

  private val chatId: Decoder[String] = entityId.at("id").at("chat")
  private val fromId: Decoder[String] = entityId.at("id").at("from")

  private val chatIdDecoder: Decoder[Option[String]] =
    NonEmptyList
      .of(
        chatId.at("message"),
        chatId.at("edited_message"),
        chatId.at("message").at("callback_query"),
        chatId.at("my_chat_member"),
        chatId.at("channel_post"),
        chatId.at("edited_channel_post"),
        fromId.at("inline_query"),
        fromId.at("callback_query")
      )
      .reduceLeft(_ or _)
      .map(Some(_))
      .handleError(_ => None)

  private given Decoder[TelegramMeta] =
    (Decoder[Long].at("update_id"), chatIdDecoder).mapN(TelegramMeta.apply)

  def parse(rawBody: String): Either[ParseError, TelegramMeta] =
    decode[TelegramMeta](rawBody).leftMap {
      case err: ParsingFailure => ParseError.InvalidJson(err.message)
      case _: DecodingFailure  => ParseError.MissingUpdateId
    }
