package dev.faustin0.bus.bot.observability

import cats.Order

enum LogLevel(val wireName: String):
  case Trace extends LogLevel("TRACE")
  case Debug extends LogLevel("DEBUG")
  case Info  extends LogLevel("INFO")
  case Warn  extends LogLevel("WARN")
  case Error extends LogLevel("ERROR")
  case Off   extends LogLevel("OFF")

object LogLevel:

  given Order[LogLevel] = Order.by(_.ordinal)

  // log4cats has no dedicated `fatal` method; `AWS_LAMBDA_LOG_LEVEL=FATAL` maps to `Error` so fatal-tier
  // setups remain valid in Scala while Lambda's host JSON filter enforces the stricter FATAL threshold.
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
