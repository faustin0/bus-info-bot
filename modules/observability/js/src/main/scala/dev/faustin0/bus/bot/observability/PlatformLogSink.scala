package dev.faustin0.bus.bot.observability

import scala.scalajs.js

import cats.effect.Sync
import cats.syntax.all.*

object PlatformLogSink:

  // Write directly to process.stdout to bypass AWS Lambda Node.js monkey-patching of console.*,
  // which prefixes or double-wraps JSON lines and breaks CloudWatch EMF parsing.
  def stdout[F[_]: Sync]: LogSink[F] = line =>
    val terminated = if line.endsWith("\n") then line else s"$line\n"
    Sync[F]
      .delay(js.Dynamic.global.process.stdout.write(terminated))
      .attempt
      .void
