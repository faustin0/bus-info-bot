package dev.faustin0.bus.bot.observability

import java.util.UUID

import cats.effect.IO
import cats.effect.std.UUIDGen
import munit.CatsEffectSuite

class TraceContextSuite extends CatsEffectSuite:
  import ObservabilityTestFixtures.deterministicUUIDGen

  private val uuid1 = UUID.fromString("11111111-2222-3333-4444-555555555555")
  private val uuid2 = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
  private val uuid3 = UUID.fromString("abcdef01-2345-6789-abcd-ef0123456789")

  test("fromHeaderOrNew preserves traceId and flags while rotating spanId for a valid traceparent") {
    val incoming = "  00-4BF92F3577B34DA6A3CE929D0E0E4736-00F067AA0BA902B7-00  "
    for
      given UUIDGen[IO] <- deterministicUUIDGen(List(uuid1))
      ctx               <- TraceContext.fromHeaderOrNew[IO](Some(incoming))
    yield
      assertEquals(ctx.traceId, "4bf92f3577b34da6a3ce929d0e0e4736")
      assertEquals(ctx.spanId, "1111111122223333")
      assertEquals(ctx.flags, "00")
      assertEquals(ctx.toTraceparent, "00-4bf92f3577b34da6a3ce929d0e0e4736-1111111122223333-00")
      assertEquals(
        ctx.correlationContext,
        Map(
          CorrelationKeys.TraceId -> "4bf92f3577b34da6a3ce929d0e0e4736",
          CorrelationKeys.SpanId  -> "1111111122223333"
        )
      )
  }

  test("fromHeaderOrNew generates new traceId and spanId when header is missing") {
    for
      given UUIDGen[IO] <- deterministicUUIDGen(List(uuid1, uuid2))
      ctx               <- TraceContext.fromHeaderOrNew[IO](None)
    yield
      assertEquals(ctx.traceId, "11111111222233334444555555555555")
      assertEquals(ctx.spanId, "aaaaaaaabbbbcccc")
      assertEquals(ctx.flags, "01")
      assertEquals(ctx.toTraceparent, "00-11111111222233334444555555555555-aaaaaaaabbbbcccc-01")
  }

  private val invalidHeaders = List(
    "empty"           -> "",
    "wrong version"   -> "01-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
    "non-hex chars"   -> "00-zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz-00f067aa0ba902b7-01",
    "short traceId"   -> "00-4bf92f35-00f067aa0ba902b7-01",
    "all-zero trace"  -> s"00-${"0" * 32}-00f067aa0ba902b7-01",
    "all-zero span"   -> s"00-4bf92f3577b34da6a3ce929d0e0e4736-${"0" * 16}-01",
    "completely junk" -> "not-a-traceparent"
  )

  invalidHeaders.foreach { case (label, raw) =>
    test(s"fromHeaderOrNew generates fresh context for invalid header ($label)") {
      for
        given UUIDGen[IO] <- deterministicUUIDGen(List(uuid1, uuid2))
        ctx               <- TraceContext.fromHeaderOrNew[IO](Some(raw))
      yield
        assertEquals(ctx.traceId, "11111111222233334444555555555555")
        assertEquals(ctx.spanId, "aaaaaaaabbbbcccc")
        assertEquals(ctx.flags, "01")
    }
  }

  test("childSpan keeps traceId and flags and rotates spanId") {
    val parent = TraceContext
      .of("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", "00")
      .getOrElse(fail("Expected valid TraceContext"))
    for
      given UUIDGen[IO] <- deterministicUUIDGen(List(uuid3))
      child             <- parent.childSpan[IO]
    yield
      assertEquals(child.traceId, parent.traceId)
      assertEquals(child.flags, parent.flags)
      assertEquals(child.spanId, "abcdef0123456789")
      assertEquals(child.toTraceparent, "00-4bf92f3577b34da6a3ce929d0e0e4736-abcdef0123456789-00")
  }

  test("TraceContext.of rejects malformed or all-zero IDs and blocks direct construction at compile time") {
    assertEquals(TraceContext.of("short", "00f067aa0ba902b7"), None)
    assertEquals(TraceContext.of("0" * 32, "00f067aa0ba902b7"), None)
    assertEquals(TraceContext.of("4bf92f3577b34da6a3ce929d0e0e4736", "0" * 16), None)
    assertEquals(TraceContext.of("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", "zz"), None)
    assert(compileErrors("""TraceContext("x", "y", "zz")""").nonEmpty)
  }
