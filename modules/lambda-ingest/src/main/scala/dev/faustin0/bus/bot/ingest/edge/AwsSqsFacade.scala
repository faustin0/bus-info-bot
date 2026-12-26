package dev.faustin0.bus.bot.ingest.edge

import scala.annotation.unused
import scala.scalajs.js
import scala.scalajs.js.annotation.{ JSGlobal, JSImport }

@js.native
@JSImport("@aws-sdk/client-sqs", "SQSClient")
class SQSClient(@unused config: js.UndefOr[js.Object] = js.undefined) extends js.Object:
  def send(command: SendMessageCommand): js.Promise[js.Any] = js.native

@js.native
@JSImport("@aws-sdk/client-sqs", "SendMessageCommand")
class SendMessageCommand(@unused input: SendMessageCommandInput) extends js.Object

trait SendMessageCommandInput extends js.Object:
  val QueueUrl: String
  val MessageBody: String
  val MessageGroupId: String
  val MessageDeduplicationId: String
  val MessageAttributes: js.Dictionary[js.Dictionary[String]]

@js.native
@JSGlobal("Buffer")
object NodeBuffer extends js.Object:
  def from(value: String, encoding: String): NodeBufferInstance = js.native

@js.native
trait NodeBufferInstance extends js.Object:
  def toString(encoding: String): String = js.native

object Base64Decoder:

  def decodeUtf8(base64: String): String =
    NodeBuffer.from(base64, "base64").toString("utf8")
