package dev.faustin0.bus.bot.observability

import cats.Order

enum LogLevel(val priority: Int, val wireName: String):
  case Trace extends LogLevel(0, "TRACE")
  case Debug extends LogLevel(1, "DEBUG")
  case Info  extends LogLevel(2, "INFO")
  case Warn  extends LogLevel(3, "WARN")
  case Error extends LogLevel(4, "ERROR")
  case Off   extends LogLevel(5, "OFF")

object LogLevel:

  given Order[LogLevel] = Order.by(_.priority)

  def fromString(raw: String): Option[LogLevel] = raw.trim.toUpperCase match
    case "TRACE"            => Some(Trace)
    case "DEBUG"            => Some(Debug)
    case "INFO"             => Some(Info)
    case "WARN" | "WARNING" => Some(Warn)
    case "ERROR" | "FATAL"  => Some(Error)
    case "OFF"              => Some(Off)
    case _                  => None

  def fromEnv(raw: Option[String], default: LogLevel = Info): LogLevel =
    raw.flatMap(fromString).getOrElse(default)
