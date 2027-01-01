package dev.faustin0.bus.bot.serverless

import io.circe.literal.*
import io.circe.parser.{ decode, parse }
import io.circe.syntax.*
import munit.FunSuite

class SqsPayloadsSuite extends FunSuite:

  test("decodes SQS FIFO event with messageGroupId and camelCase traceparent attribute") {
    val traceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
    val body        = """{"update_id":201,"message":{"message_id":9,"date":1735051015,"chat":{"id":42},"text":"303"}}"""
    val rawEvent    =
      json"""{
        "Records": [
          {
            "messageId": "msg-1",
            "body": $body,
            "attributes": {
              "MessageGroupId": "42",
              "SentTimestamp": "1735051015123"
            },
            "messageAttributes": {
              "traceparent": {
                "stringValue": $traceparent,
                "dataType": "String"
              }
            }
          }
        ]
      }""".noSpaces

    assertEquals(
      decode[SqsEvent](rawEvent),
      Right(
        SqsEvent(
          List(
            SqsRecord(
              messageId = "msg-1",
              body = body,
              messageGroupId = Some("42"),
              traceparent = Some(traceparent)
            )
          )
        )
      )
    )
  }

  test("decodes case-insensitive traceparent attribute and PascalCase StringValue fallback") {
    val traceparent = "00-99887766554433221100ffeeddccbbaa-0011223344556677-01"
    val rawEvent    =
      json"""{
        "Records": [
          {
            "messageId": "msg-2",
            "body": "{}",
            "messageAttributes": {
              "Traceparent": {
                "StringValue": $traceparent
              }
            }
          }
        ]
      }""".noSpaces

    assertEquals(
      decode[SqsEvent](rawEvent),
      Right(
        SqsEvent(
          List(
            SqsRecord(
              messageId = "msg-2",
              body = "{}",
              messageGroupId = None,
              traceparent = Some(traceparent)
            )
          )
        )
      )
    )
  }

  test("handles missing, null, blank, or non-object attributes and messageAttributes gracefully") {
    val rawEvent =
      json"""{
        "Records": [
          {
            "messageId": "msg-3",
            "body": "{}",
            "attributes": null,
            "messageAttributes": null
          },
          {
            "messageId": "msg-4",
            "body": "{}",
            "attributes": { "MessageGroupId": "   " },
            "messageAttributes": { "traceparent": { "stringValue": "  " } }
          },
          {
            "messageId": "msg-5",
            "body": "{}",
            "attributes": "unexpected",
            "messageAttributes": 42
          }
        ]
      }""".noSpaces

    assertEquals(
      decode[SqsEvent](rawEvent),
      Right(
        SqsEvent(
          List(
            SqsRecord(messageId = "msg-3", body = "{}", messageGroupId = None, traceparent = None),
            SqsRecord(messageId = "msg-4", body = "{}", messageGroupId = None, traceparent = None),
            SqsRecord(messageId = "msg-5", body = "{}", messageGroupId = None, traceparent = None)
          )
        )
      )
    )
  }

  test("fails decoding when Records is missing or messageId is blank") {
    assert(decode[SqsEvent]("{}").isLeft)
    assert(
      decode[SqsEvent](
        json"""{"Records":[{"messageId":"   ","body":"{}"}]}""".noSpaces
      ).isLeft
    )
  }

  test("encodes SqsBatchResponse for empty and populated batchItemFailures") {
    assertEquals(
      parse(SqsBatchResponse.Empty.asJson.noSpaces),
      Right(json"""{"batchItemFailures":[]}""")
    )

    val resp = SqsBatchResponse(List(BatchItemFailure("msg-1"), BatchItemFailure("msg-2")))
    assertEquals(
      parse(resp.asJson.noSpaces),
      Right(
        json"""{
          "batchItemFailures": [
            { "itemIdentifier": "msg-1" },
            { "itemIdentifier": "msg-2" }
          ]
        }"""
      )
    )
  }
