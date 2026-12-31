package dev.faustin0.bus.bot.observability

/** Well-known structured-context keys that [[CloudWatchJsonLogger]] lifts out of `attributes` into top-level
  * correlation fields (`faas.invocation_id`, `trace_id`, `span_id`).
  *
  * Always build correlation context through these constants / helpers (or [[TraceContext.correlationContext]]) instead
  * of raw strings, so a typo cannot silently demote a correlation field into `attributes`.
  */
object CorrelationKeys:
  val InvocationId: String = "invocation_id"
  val TraceId: String      = "trace_id"
  val SpanId: String       = "span_id"

  val All: Set[String] = Set(InvocationId, TraceId, SpanId)

  def invocationContext(invocationId: String): Map[String, String] =
    Map(InvocationId -> invocationId)
