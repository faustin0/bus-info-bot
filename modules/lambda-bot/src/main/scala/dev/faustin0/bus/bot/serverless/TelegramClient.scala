package dev.faustin0.bus.bot.serverless

import dev.faustin0.bus.bot.observability.TraceContext

trait TelegramClient[F[_]]:
  def sendMessage(request: SendMessageRequest, traceCtx: TraceContext): F[Unit]
