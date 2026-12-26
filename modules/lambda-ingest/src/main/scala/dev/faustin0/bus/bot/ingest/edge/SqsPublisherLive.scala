package dev.faustin0.bus.bot.ingest.edge

import scala.scalajs.js

import cats.effect.IO
import dev.faustin0.bus.bot.ingest.{ SqsMessage, SqsPublisher }

object SqsPublisherLive:

  def live(client: SQSClient, queueUrl: String): SqsPublisher[IO] =
    (msg: SqsMessage) =>
      val input = new SendMessageCommandInput:
        override val QueueUrl: String                                        = queueUrl
        override val MessageBody: String                                     = msg.body
        override val MessageGroupId: String                                  = msg.groupId
        override val MessageDeduplicationId: String                          = msg.deduplicationId
        override val MessageAttributes: js.Dictionary[js.Dictionary[String]] =
          js.Dictionary(
            "traceparent" -> js.Dictionary(
              "DataType"    -> "String",
              "StringValue" -> msg.traceparent
            )
          )

      IO.fromPromise(IO(client.send(new SendMessageCommand(input)))).void
