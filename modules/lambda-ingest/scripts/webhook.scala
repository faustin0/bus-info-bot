//> using scala 3.10.1
//> using dep com.lihaoyi::upickle:4.4.3
//> using dep com.lihaoyi::mainargs:0.7.8
//> using options -release 21
//> using options -deprecation -feature -unchecked
//> using options -Wunused:all -Wvalue-discard -Wnonunit-statement -Werror

import java.net.{ ConnectException, URI, UnknownHostException }
import java.net.http.{ HttpClient, HttpRequest, HttpResponse, HttpTimeoutException }
import java.nio.charset.Charset
import java.security.SecureRandom
import java.time.{ Duration, Instant }
import java.util.{ Arrays, Base64, Locale }

import scala.annotation.tailrec
import scala.io.StdIn
import scala.language.strictEquality
import scala.util.{ Try, Using }
import scala.util.control.NonFatal

import mainargs.{ arg, main as cliMain, Flag, ParserForClass, ParserForMethods }
import upickle.implicits.key

/** Functional CLI to manage the Telegram webhook for `lambda-ingest`.
  *
  * Usage: scala-cli run modules/lambda-ingest/scripts/webhook.scala scala-cli run
  * modules/lambda-ingest/scripts/webhook.scala -- set [--url <url>] [--dry-run] scala-cli run
  * modules/lambda-ingest/scripts/webhook.scala -- info [--json] scala-cli run
  * modules/lambda-ingest/scripts/webhook.scala -- delete [--drop-pending-updates] scala-cli run
  * modules/lambda-ingest/scripts/webhook.scala -- generate-secret [--json] scala-cli run
  * modules/lambda-ingest/scripts/webhook.scala -- --help
  */
object WebhookScript:

  private val ConnectTimeout = Duration.ofSeconds(10)
  private val RequestTimeout = Duration.ofSeconds(15)
  private val MaxPromptTries = 3

  private val EnvBotToken    = "TELEGRAM_BOT_TOKEN"
  private val EnvWebhookUrl  = "WEBHOOK_URL"
  private val EnvSecretToken = "TELEGRAM_WEBHOOK_SECRET_TOKEN"

  // ---------------------------------------------------------------------------
  // uPickle Configuration (REST-standard null/omitted Option[T])
  // ---------------------------------------------------------------------------

  object JsonCodec extends upickle.AttributeTagged:
    override def serializeDefaults: Boolean = false

    override given OptionWriter[T: Writer]: Writer[Option[T]] =
      summon[Writer[T]].comap[Option[T]] {
        case None    => null.asInstanceOf[T]
        case Some(x) => x
      }

    override given OptionReader[T: Reader]: Reader[Option[T]] =
      new Reader.Delegate[Any, Option[T]](summon[Reader[T]].map(Some.apply)):
        override def visitNull(index: Int): Option[T] = None

  import JsonCodec.{ read, writeJs, ReadWriter, Reader, Writer }

  // ---------------------------------------------------------------------------
  // Domain Model & Compile-Time Safe Opaque Types
  // ---------------------------------------------------------------------------

  enum ApiMethod(val rpcName: String) derives CanEqual:
    case SetWebhook     extends ApiMethod("setWebhook")
    case GetWebhookInfo extends ApiMethod("getWebhookInfo")
    case DeleteWebhook  extends ApiMethod("deleteWebhook")

  object Domain:
    opaque type BotToken = String

    object BotToken:
      given CanEqual[BotToken, BotToken] = CanEqual.derived

      // Only enforce what our local URI builder needs (non-empty, single path segment); Telegram validates the token itself.
      def parse(raw: String): Either[String, BotToken] =
        val trimmed = raw.trim
        if trimmed.isEmpty then Left("Bot token must not be empty")
        else if trimmed.exists(c => c.isWhitespace || c.isControl || c == '/' || c == '?' || c == '#') then
          Left("Bot token contains whitespace or URL delimiter characters")
        else Right(trimmed)

      extension (token: BotToken)

        def startsWithBotPrefix: Boolean =
          token.length > 3 && token.substring(0, 3).equalsIgnoreCase("bot") && token.charAt(3).isDigit

        private def colonIndex: Int =
          token.indexOf(':')

        private def secretPartOpt: Option[String] =
          val idx = colonIndex
          if idx >= 0 && idx + 1 < token.length then Some(token.substring(idx + 1)) else None

        def masked: String =
          val idx = colonIndex
          if idx > 0 && idx + 1 < token.length then s"${token.substring(0, idx)}:*** (${token.length - idx - 1} chars)"
          else s"*** (${token.length} chars)"

        def redactedEndpoint(method: ApiMethod): String =
          val idx   = colonIndex
          val badge = if idx > 0 then s"${token.substring(0, idx)}:***" else "***"
          s"https://api.telegram.org/bot$badge/${method.rpcName}"

        def apiUri(method: ApiMethod): URI =
          new URI("https", "api.telegram.org", s"/bot$token/${method.rpcName}", null)

        def matchesSecret(candidate: String): Boolean =
          candidate == token || secretPartOpt.contains(candidate)

        def scrub(text: String): String =
          val step1 = text.replace(token, "<redacted-bot-token>")
          val idx   = colonIndex
          secretPartOpt match
            case Some(secret) if idx > 0 && secret.length >= 4 =>
              val id = token.substring(0, idx)
              step1
                .replace(s"$id%3A$secret", "<redacted-bot-token>")
                .replace(s"$id%3a$secret", "<redacted-bot-token>")
                .replace(secret, "<redacted-bot-secret>")
            case _                                             =>
              step1

    opaque type WebhookUrl = String

    object WebhookUrl:
      given CanEqual[WebhookUrl, WebhookUrl] = CanEqual.derived

      def parse(raw: String): Either[String, WebhookUrl] =
        val trimmed = raw.trim
        Either.cond(trimmed.nonEmpty, trimmed, "Webhook URL must not be empty")

      extension (url: WebhookUrl) def asString: String = url

    opaque type SecretToken = String

    object SecretToken:
      given CanEqual[SecretToken, SecretToken] = CanEqual.derived

      def parse(raw: String, botToken: Option[BotToken] = None): Either[String, SecretToken] =
        import BotToken.matchesSecret
        val trimmed = raw.trim
        if trimmed.isEmpty then Left("Webhook secret token must not be empty")
        else if botToken.exists(_.matchesSecret(trimmed)) then
          Left(
            "Do not reuse your Telegram Bot Token as the webhook secret token; generate a separate one with 'generate-secret'"
          )
        else Right(trimmed)

      def generate(numBytes: Int = 32): SecretToken =
        val bytes = new Array[Byte](numBytes)
        new SecureRandom().nextBytes(bytes)
        Base64.getUrlEncoder.withoutPadding().encodeToString(bytes)

      extension (secret: SecretToken)
        def charLength: Int = secret.length
        def masked: String  = s"*** (${secret.length} chars)"
        def reveal: String  = secret

        def scrub(text: String): String =
          if secret.length >= 4 then text.replace(secret, "<redacted-secret-token>") else text

    opaque type MaxConnections = Int

    object MaxConnections:
      given CanEqual[MaxConnections, MaxConnections] = CanEqual.derived

      def fromInt(n: Int): MaxConnections = n

      def parse(raw: String): Either[String, MaxConnections] =
        raw.trim.toIntOption.toRight(s"max-connections must be an integer (got '${raw.trim}')")

      extension (mc: MaxConnections) def toInt: Int = mc

  export Domain.{ BotToken, MaxConnections, SecretToken, WebhookUrl }

  enum HttpVerb:
    case Get
    case Post(body: ujson.Value)

  enum PendingUpdatesPolicy derives CanEqual:
    case Preserve, Drop

  enum ExecutionMode derives CanEqual:
    case Live, DryRun

  enum OutputMode derives CanEqual:
    case Pretty, Json

  enum ColorMode derives CanEqual:
    case Auto, Never

  final case class GlobalOptions(
    executionMode: ExecutionMode = ExecutionMode.Live,
    outputMode: OutputMode = OutputMode.Pretty,
    colorMode: ColorMode = ColorMode.Auto
  ) derives CanEqual

  enum CliAction derives CanEqual:
    case Prompt
    case Help
    case GenerateSecret
    case Info
    case Delete(pendingPolicy: PendingUpdatesPolicy)

    case Set(
      urlArg: Option[String],
      maxConnections: Option[MaxConnections],
      pendingPolicy: PendingUpdatesPolicy
    )

  final case class CliInvocation(
    action: CliAction,
    options: GlobalOptions
  ) derives CanEqual

  enum Command derives CanEqual:
    case GenerateSecret
    case Info(botToken: BotToken)
    case Delete(botToken: BotToken, pendingPolicy: PendingUpdatesPolicy)

    case Set(
      botToken: BotToken,
      webhookUrl: WebhookUrl,
      secretToken: SecretToken,
      maxConnections: Option[MaxConnections],
      pendingPolicy: PendingUpdatesPolicy
    )

  // ---------------------------------------------------------------------------
  // Telegram Wire Models (uPickle Derived Codecs)
  // ---------------------------------------------------------------------------

  final case class SetWebhookRequest(
    url: String,
    @key("secret_token") secretToken: String,
    @key("max_connections") maxConnections: Option[Int] = None,
    @key("drop_pending_updates") dropPendingUpdates: Option[Boolean] = None
  ) derives Writer

  final case class DeleteWebhookRequest(
    @key("drop_pending_updates") dropPendingUpdates: Option[Boolean] = None
  ) derives Writer

  final case class TelegramParameters(
    @key("retry_after") retryAfter: Option[Int] = None
  ) derives Reader,
        CanEqual

  final case class TelegramEnvelope(
    ok: Boolean,
    result: Option[ujson.Value] = None,
    description: Option[String] = None,
    @key("error_code") errorCode: Option[Int] = None,
    parameters: Option[TelegramParameters] = None
  ) derives Reader:
    def retryAfter: Option[Int] = parameters.flatMap(_.retryAfter)

  final case class WebhookInfo(
    url: String,
    @key("has_custom_certificate") hasCustomCertificate: Boolean = false,
    @key("pending_update_count") pendingUpdateCount: Int = 0,
    @key("ip_address") ipAddress: Option[String] = None,
    @key("last_error_date") lastErrorDate: Option[Long] = None,
    @key("last_error_message") lastErrorMessage: Option[String] = None,
    @key("last_synchronization_error_date") lastSynchronizationErrorDate: Option[Long] = None,
    @key("max_connections") maxConnections: Option[Int] = None,
    @key("allowed_updates") allowedUpdates: List[String] = Nil
  ) derives ReadWriter,
        CanEqual

  type FieldIssue = (field: String, reason: String)

  enum NetworkFailureKind derives CanEqual:
    case TimedOut, Unreachable, Other

  enum CliError derives CanEqual:
    case Usage(message: String)
    case Validation(issues: List[FieldIssue])
    case Cancelled(reason: String)
    case Network(method: ApiMethod, kind: NetworkFailureKind, reason: String)

    case TelegramApi(
      method: ApiMethod,
      httpStatus: Int,
      errorCode: Option[Int],
      description: String,
      retryAfter: Option[Int],
      hasBotPrefix: Boolean
    )

    case Protocol(method: ApiMethod, httpStatus: Int, reason: String)

    def exitCode: Int =
      this match
        case Usage(_) | Validation(_)                                             => 2
        case Cancelled(_)                                                         => 130
        case Network(_, _, _) | TelegramApi(_, _, _, _, _, _) | Protocol(_, _, _) => 1

  // ---------------------------------------------------------------------------
  // Pure CLI Definition via mainargs
  // ---------------------------------------------------------------------------

  @cliMain
  final case class SharedFlags(
    @arg(name = "dry-run", short = 'n', doc = "Preview redacted API call without sending network requests")
    dryRun: Flag = Flag(),
    @arg(doc = "Emit pure JSON on stdout (diagnostics go to stderr)")
    json: Flag = Flag(),
    @arg(name = "no-color", doc = "Disable ANSI colors (also respects NO_COLOR)")
    noColor: Flag = Flag()
  ):

    def toGlobalOptions: GlobalOptions =
      GlobalOptions(
        executionMode = if dryRun.value then ExecutionMode.DryRun else ExecutionMode.Live,
        outputMode = if json.value then OutputMode.Json else OutputMode.Pretty,
        colorMode = if noColor.value then ColorMode.Never else ColorMode.Auto
      )

  object SharedFlags:
    given ParserForClass[SharedFlags] = ParserForClass[SharedFlags]

  object CliRoutes:

    @cliMain(name = "set", doc = "Configure the Telegram webhook URL + secret token, then verify status")
    def set(
      @arg(doc = "Target webhook URL (overrides WEBHOOK_URL)")
      url: Option[String] = None,
      @arg(name = "max-connections", doc = "Telegram max simultaneous connections")
      maxConnections: Option[Int] = None,
      @arg(name = "drop-pending-updates", doc = "Drop queued updates on Telegram")
      dropPendingUpdates: Flag = Flag(),
      shared: SharedFlags
    ): CliInvocation =
      CliInvocation(
        action = CliAction.Set(
          urlArg = url,
          maxConnections = maxConnections.map(MaxConnections.fromInt),
          pendingPolicy = if dropPendingUpdates.value then PendingUpdatesPolicy.Drop else PendingUpdatesPolicy.Preserve
        ),
        options = shared.toGlobalOptions
      )

    @cliMain(name = "info", doc = "Inspect current webhook URL, pending updates, and last delivery error")
    def info(shared: SharedFlags): CliInvocation =
      CliInvocation(CliAction.Info, shared.toGlobalOptions)

    @cliMain(name = "delete", doc = "Detach the Telegram webhook")
    def delete(
      @arg(name = "drop-pending-updates", doc = "Drop queued updates on Telegram")
      dropPendingUpdates: Flag = Flag(),
      shared: SharedFlags
    ): CliInvocation =
      CliInvocation(
        action = CliAction.Delete(
          if dropPendingUpdates.value then PendingUpdatesPolicy.Drop else PendingUpdatesPolicy.Preserve
        ),
        options = shared.toGlobalOptions
      )

    @cliMain(name = "generate-secret", doc = "Generate a 256-bit cryptographically random secret token (offline)")
    def generateSecret(shared: SharedFlags): CliInvocation =
      CliInvocation(CliAction.GenerateSecret, shared.toGlobalOptions)

  object CliParser:
    private val SecretFlagNames = Set("--token", "--bot-token", "--secret", "--secret-token")
    private val methodsParser   = ParserForMethods(CliRoutes)
    private val sharedParser    = summon[ParserForClass[SharedFlags]]

    def renderHelp(style: Palette): String =
      val generated = methodsParser.helpText()
      List(
        s"${style.bold("Telegram Webhook CLI")} ${style.dim("(Scala CLI + uPickle + mainargs)")}",
        "",
        generated.trim,
        "",
        style.bold("Environment Variables:"),
        s"  ${style.code(EnvBotToken)}                 Bot token from @BotFather (prompted with hidden input if unset)",
        s"  ${style.code(EnvWebhookUrl)}                        Webhook URL for 'set' (prompted if unset)",
        s"  ${style.code(EnvSecretToken)}     Webhook secret token for 'set' (prompted hidden if unset)"
      ).mkString("\n")

    def parse(args: List[String]): Either[CliError, CliInvocation] =
      findSecretFlag(args) match
        case Some(flagName) =>
          Left(
            CliError.Usage(
              s"Refusing secret via CLI flag '$flagName': CLI arguments leak in process listings and shell history. Use $EnvBotToken / $EnvSecretToken or the hidden prompt."
            )
          )
        case None           =>
          if args.exists(a => a == "-h" || a == "--help" || a == "help") then
            val noColor = if args.contains("--no-color") then ColorMode.Never else ColorMode.Auto
            Right(CliInvocation(CliAction.Help, GlobalOptions(colorMode = noColor)))
          else if args.isEmpty || args.forall(_.startsWith("-")) then
            // No subcommand given (e.g. interactive mode `webhook.scala` or `webhook.scala -- --dry-run`)
            sharedParser
              .constructEither(args)
              .bimap(
                err => CliError.Usage(err.trim),
                flags => CliInvocation(CliAction.Prompt, flags.toGlobalOptions)
              )
          else
            val normalized = normalizeActionAlias(args)
            methodsParser.runEither(normalized, allowPositional = false) match
              case Right(inv: CliInvocation) => Right(inv)
              case Right(_)                  => Left(CliError.Usage("Unexpected parser output"))
              case Left(err)                 => Left(CliError.Usage(err.trim))

    extension [L, R, L2, R2](either: Either[L, R])

      private def bimap(fl: L => L2, fr: R => R2): Either[L2, R2] =
        either match
          case Left(l)  => Left(fl(l))
          case Right(r) => Right(fr(r))

    def parseActionWord(raw: String): Either[String, CliAction] =
      raw.trim.toLowerCase(Locale.ROOT) match
        case "set" | "1" | "s"                            =>
          Right(CliAction.Set(None, None, PendingUpdatesPolicy.Preserve))
        case "info" | "status" | "2" | "i"                =>
          Right(CliAction.Info)
        case "delete" | "remove" | "unset" | "3" | "d"    =>
          Right(CliAction.Delete(PendingUpdatesPolicy.Preserve))
        case "generate-secret" | "gen-secret" | "4" | "g" =>
          Right(CliAction.GenerateSecret)
        case other                                        =>
          Left(s"Unknown action '$other'. Expected one of: set, info, delete, generate-secret")

    // Intercept secret flags before mainargs sees them so secret values are never echoed in unknown-argument errors.
    private def findSecretFlag(args: List[String]): Option[String] =
      args.collectFirst {
        case a if SecretFlagNames.contains(a) || SecretFlagNames.exists(name => a.startsWith(s"$name=")) =>
          a.takeWhile(_ != '=')
      }

    private def normalizeActionAlias(args: List[String]): List[String] =
      args match
        case head :: tail =>
          val mapped = head.toLowerCase(Locale.ROOT) match
            case "status"           => "info"
            case "remove" | "unset" => "delete"
            case "gen-secret"       => "generate-secret"
            case _                  => head
          mapped :: tail
        case Nil          => Nil

  // ---------------------------------------------------------------------------
  // Capabilities (Pure Core / Thin Edge)
  // ---------------------------------------------------------------------------

  trait EnvReader:
    def get(name: String): Option[String]

    final def nonEmpty(name: String): Option[String] =
      get(name).map(_.trim).filter(_.nonEmpty)

  trait Terminal:
    def isInteractiveInput: Boolean
    def isInteractiveOutput: Boolean
    def supportsUnicode: Boolean
    def readLine(prompt: String): Option[String]
    def readSecret(prompt: String): Option[String]
    def out(line: String): Unit
    def err(line: String): Unit

  final case class HttpReply(statusCode: Int, body: String) derives CanEqual

  enum TransportError derives CanEqual:
    case Interrupted
    case TimedOut(detail: String)
    case Unreachable(detail: String)
    case Failed(detail: String)

  trait HttpTransport:
    def send(verb: HttpVerb, uri: URI): Either[TransportError, HttpReply]

  // ---------------------------------------------------------------------------
  // Entrypoint & Live Interpreters
  // ---------------------------------------------------------------------------

  def main(args: Array[String]): Unit =
    given EnvReader = LiveEnvReader
    given Terminal  = LiveTerminal()

    val code = runWith(args.toList, withLiveHttp)
    if code != 0 then sys.exit(code)

  def runWith(
    args: List[String],
    provideHttp: (HttpTransport => Either[CliError, Unit]) => Either[CliError, Unit]
  )(using env: EnvReader, term: Terminal): Int =
    val initialStyle = Palette.resolve(ColorMode.Auto)
    CliParser.parse(args) match
      case Left(err)         =>
        renderError(err)(using term, initialStyle)
        err.exitCode
      case Right(invocation) =>
        given style: Palette = Palette.resolve(invocation.options.colorMode)
        val outcome          =
          invocation.action match
            case CliAction.Help           =>
              term.out(CliParser.renderHelp(style))
              Right(())
            case CliAction.GenerateSecret =>
              executeGenerateSecret(invocation.options)
            case other                    =>
              resolveAction(other).flatMap { resolvedAction =>
                collectCommand(resolvedAction, invocation.options).flatMap {
                  case Command.GenerateSecret =>
                    executeGenerateSecret(invocation.options)
                  case networkCommand         =>
                    invocation.options.executionMode match
                      case ExecutionMode.DryRun => executeDryRun(networkCommand, invocation.options)
                      case ExecutionMode.Live   =>
                        provideHttp { transport =>
                          given HttpTransport = transport
                          executeLive(networkCommand, invocation.options)
                        }
                }
              }

        outcome match
          case Right(()) => 0
          case Left(err) =>
            renderError(err)
            err.exitCode

  private object LiveEnvReader extends EnvReader:
    def get(name: String): Option[String] = sys.env.get(name)

  final private class LiveTerminal extends Terminal:
    private val consoleOpt = Option(System.console())
    private val charset    = consoleOpt.map(_.charset()).getOrElse(Charset.defaultCharset())

    val isInteractiveInput: Boolean  = consoleOpt.isDefined
    val isInteractiveOutput: Boolean = consoleOpt.isDefined
    val supportsUnicode: Boolean     = charset.newEncoder().canEncode("✓✗⚠•—")

    def readLine(prompt: String): Option[String] =
      consoleOpt match
        case Some(c) => Option(c.readLine("%s", prompt))
        case None    =>
          System.err.print(prompt)
          System.err.flush()
          Option(StdIn.readLine())

    def readSecret(prompt: String): Option[String] =
      consoleOpt match
        case Some(c) =>
          Option(c.readPassword("%s", prompt)).map { chars =>
            try new String(chars)
            finally Arrays.fill(chars, '\u0000')
          }
        case None    =>
          System.err.print(prompt)
          System.err.flush()
          Option(StdIn.readLine())

    def out(line: String): Unit =
      Console.out.println(line)

    def err(line: String): Unit =
      System.err.println(line)

  private def withLiveHttp(run: HttpTransport => Either[CliError, Unit]): Either[CliError, Unit] =
    val client = HttpClient
      .newBuilder()
      .version(HttpClient.Version.HTTP_2)
      .connectTimeout(ConnectTimeout)
      // Telegram Bot API never redirects; refusing redirects prevents credential/context leaks on MITM/misconfig.
      .followRedirects(HttpClient.Redirect.NEVER)
      .build()

    // `shutdownNow()` tears down idle HTTP/2 selector threads immediately after synchronous calls finish.
    val closeable: AutoCloseable = () =>
      val _ = client.shutdownNow()
      client.close()

    Using.resource(closeable) { _ =>
      val transport = new HttpTransport:
        def send(verb: HttpVerb, uri: URI): Either[TransportError, HttpReply] =
          val builder = HttpRequest.newBuilder(uri).timeout(RequestTimeout)
          val request = verb match
            case HttpVerb.Get        => builder.GET().build()
            case HttpVerb.Post(json) =>
              builder
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(ujson.write(json)))
                .build()

          try
            val resp = client.send(request, HttpResponse.BodyHandlers.ofString())
            Right(HttpReply(resp.statusCode(), resp.body()))
          catch
            case _: InterruptedException                       =>
              Thread.currentThread().interrupt()
              Left(TransportError.Interrupted)
            case ex: HttpTimeoutException                      =>
              Left(TransportError.TimedOut(safeMessage(ex)))
            case ex: (ConnectException | UnknownHostException) =>
              Left(TransportError.Unreachable(safeMessage(ex)))
            case NonFatal(ex)                                  =>
              Left(TransportError.Failed(s"${ex.getClass.getSimpleName}: ${safeMessage(ex)}"))

      run(transport)
    }

  private def safeMessage(ex: Throwable): String =
    Option(ex.getMessage).map(_.trim).filter(_.nonEmpty).getOrElse(ex.getClass.getSimpleName)

  // ---------------------------------------------------------------------------
  // Interactive & Environment Input Resolution
  // ---------------------------------------------------------------------------

  private def resolveAction(action: CliAction)(using term: Terminal, style: Palette): Either[CliError, CliAction] =
    action match
      case CliAction.Prompt =>
        if !term.isInteractiveInput then
          Left(
            CliError.Usage(
              "No action specified in non-interactive mode. Pass one of: set, info, delete, generate-secret"
            )
          )
        else
          term.err(style.bold("Telegram Webhook CLI"))
          promptValidated(
            label = "Action [1=set, 2=info, 3=delete, 4=generate-secret]",
            default = Some("set"),
            secret = false
          )(CliParser.parseActionWord)
      case concrete         =>
        Right(concrete)

  private def collectCommand(
    action: CliAction,
    options: GlobalOptions
  )(using env: EnvReader, term: Terminal, style: Palette): Either[CliError, Command] =
    action match
      case CliAction.GenerateSecret | CliAction.Help | CliAction.Prompt =>
        Right(Command.GenerateSecret)

      case CliAction.Info =>
        resolveBotToken(options).map(Command.Info.apply)

      case CliAction.Delete(pendingPolicy) =>
        resolveBotToken(options).map(token => Command.Delete(token, pendingPolicy))

      case CliAction.Set(urlArg, maxConnections, pendingPolicy) =>
        collectSetCommand(urlArg, maxConnections, pendingPolicy, options)

  private def resolveBotToken(
    options: GlobalOptions
  )(using env: EnvReader, term: Terminal, style: Palette): Either[CliError, BotToken] =
    env.nonEmpty(EnvBotToken) match
      case Some(raw) =>
        BotToken.parse(raw) match
          case Left(reason) => Left(CliError.Validation(List((field = EnvBotToken, reason = reason))))
          case Right(token) =>
            logStatus(options, s"${style.ok} Bot token loaded from ${style.code(EnvBotToken)} (${token.masked})")
            Right(token)
      case None      =>
        promptRequired(
          fieldName = EnvBotToken,
          label = "Telegram Bot Token (@BotFather)",
          secret = true
        )(BotToken.parse)

  private enum Prevalidated[+A] derives CanEqual:
    case Provided(source: String, value: A)
    case Missing

  private def prevalidate[A](
    sourceOpt: Option[(source: String, raw: String)]
  )(parse: String => Either[String, A]): Either[List[FieldIssue], Prevalidated[A]] =
    sourceOpt match
      case None      => Right(Prevalidated.Missing)
      case Some(src) =>
        parse(src.raw) match
          case Right(value) => Right(Prevalidated.Provided(src.source, value))
          case Left(reason) => Left(List((field = src.source, reason = reason)))

  private def zip3[A, B, C](
    ea: Either[List[FieldIssue], A],
    eb: Either[List[FieldIssue], B],
    ec: Either[List[FieldIssue], C]
  ): Either[List[FieldIssue], (A, B, C)] =
    (ea, eb, ec) match
      case (Right(a), Right(b), Right(c)) => Right((a, b, c))
      case _                              =>
        Left(List(ea, eb, ec).collect { case Left(issues) => issues }.flatten)

  private def collectSetCommand(
    urlArg: Option[String],
    maxConnections: Option[MaxConnections],
    pendingPolicy: PendingUpdatesPolicy,
    options: GlobalOptions
  )(using env: EnvReader, term: Terminal, style: Palette): Either[CliError, Command.Set] =
    val botSrc    = env.nonEmpty(EnvBotToken).map(raw => (source = EnvBotToken, raw = raw))
    val urlSrc    = urlArg
      .map(raw => (source = "--url", raw = raw))
      .orElse(env.nonEmpty(EnvWebhookUrl).map(raw => (source = EnvWebhookUrl, raw = raw)))
    val secretSrc = env.nonEmpty(EnvSecretToken).map(raw => (source = EnvSecretToken, raw = raw))

    val preBot    = prevalidate(botSrc)(BotToken.parse)
    val knownBot  = preBot.toOption.collect { case Prevalidated.Provided(_, bt) => bt }
    val preUrl    = prevalidate(urlSrc)(WebhookUrl.parse)
    val preSecret = prevalidate(secretSrc)(raw => SecretToken.parse(raw, knownBot))

    zip3(preBot, preUrl, preSecret).left
      .map(CliError.Validation.apply)
      .flatMap { case (botPre, urlPre, secretPre) =>
        for
          botToken <- botPre match
                        case Prevalidated.Provided(src, token) =>
                          logStatus(options, s"${style.ok} Bot token loaded from ${style.code(src)} (${token.masked})")
                          Right(token)
                        case Prevalidated.Missing              =>
                          promptRequired(EnvBotToken, "Telegram Bot Token (@BotFather)", secret = true)(BotToken.parse)

          webhookUrl <- urlPre match
                          case Prevalidated.Provided(src, url) =>
                            logStatus(
                              options,
                              s"${style.ok} Webhook URL loaded from ${style.code(src)} (${url.asString})"
                            )
                            Right(url)
                          case Prevalidated.Missing            =>
                            promptRequired(EnvWebhookUrl, "Webhook URL", secret = false)(WebhookUrl.parse)

          secretToken <- secretPre match
                           case Prevalidated.Provided(src, preChecked) =>
                             SecretToken.parse(preChecked.reveal, Some(botToken)) match
                               case Left(reason)  => Left(CliError.Validation(List((field = src, reason = reason))))
                               case Right(secret) =>
                                 logStatus(
                                   options,
                                   s"${style.ok} Secret token loaded from ${style.code(src)} (${secret.masked})"
                                 )
                                 Right(secret)
                           case Prevalidated.Missing                   =>
                             promptRequired(
                               EnvSecretToken,
                               "Webhook Secret Token",
                               secret = true
                             )(raw => SecretToken.parse(raw, Some(botToken)))
        yield Command.Set(
          botToken = botToken,
          webhookUrl = webhookUrl,
          secretToken = secretToken,
          maxConnections = maxConnections,
          pendingPolicy = pendingPolicy
        )
      }

  private def promptRequired[A](
    fieldName: String,
    label: String,
    secret: Boolean
  )(validate: String => Either[String, A])(using term: Terminal, style: Palette): Either[CliError, A] =
    if !term.isInteractiveInput then
      if secret then
        term.err(
          s"${style.warn} No TTY detected for $label ${style.dash} reading from stdin (prefer setting $fieldName)."
        )
      val rawOpt = if secret then term.readSecret(s"$label: ") else term.readLine(s"$label: ")
      rawOpt match
        case None      =>
          Left(
            CliError.Validation(
              List((field = fieldName, reason = s"Missing input (set $fieldName in non-interactive environments)"))
            )
          )
        case Some(raw) =>
          validate(raw).left.map(reason => CliError.Validation(List((field = fieldName, reason = reason))))
    else promptValidated(label = label, default = None, secret = secret)(validate)

  private def promptValidated[A](
    label: String,
    default: Option[String],
    secret: Boolean
  )(validate: String => Either[String, A])(using term: Terminal, style: Palette): Either[CliError, A] =
    val suffix =
      if secret then style.dim(" (hidden)")
      else default.fold("")(d => style.dim(s" [$d]"))
    val prompt = s"$label$suffix: "

    @tailrec
    def attempt(remaining: Int): Either[CliError, A] =
      val rawOpt = if secret then term.readSecret(prompt) else term.readLine(prompt)
      rawOpt match
        case None      =>
          Left(CliError.Cancelled(s"Input cancelled while reading $label"))
        case Some(raw) =>
          val candidate =
            val trimmed = raw.trim
            if trimmed.nonEmpty then trimmed else default.getOrElse("")
          validate(candidate) match
            case Right(valid) => Right(valid)
            case Left(reason) =>
              if remaining > 1 && term.isInteractiveInput then
                term.err(s"  ${style.fail} $reason ${style.dim(s"(${remaining - 1} attempt(s) left)")}")
                attempt(remaining - 1)
              else Left(CliError.Validation(List((field = label, reason = reason))))

    attempt(MaxPromptTries)

  // ---------------------------------------------------------------------------
  // Command Execution (GenerateSecret, DryRun, Live)
  // ---------------------------------------------------------------------------

  private def executeGenerateSecret(
    options: GlobalOptions
  )(using term: Terminal, style: Palette): Either[CliError, Unit] =
    val token = SecretToken.generate()
    options.outputMode match
      case OutputMode.Json   =>
        term.out(ujson.write(ujson.Obj("secret_token" -> token.reveal), indent = 2))
      case OutputMode.Pretty =>
        term.out(token.reveal)
        term.err(
          s"${style.ok} Generated 256-bit URL-safe secret token (${token.charLength} chars). Configure it in GitHub Secrets ($EnvSecretToken) and pass it when running 'set'."
        )
    Right(())

  private def executeDryRun(
    command: Command,
    options: GlobalOptions
  )(using term: Terminal, style: Palette): Either[CliError, Unit] =
    command match
      case Command.GenerateSecret =>
        executeGenerateSecret(options)

      case Command.Info(botToken) =>
        emitDryRun(ApiMethod.GetWebhookInfo, botToken, redactedPayload = None, options)

      case Command.Delete(botToken, pendingPolicy) =>
        emitDryRun(ApiMethod.DeleteWebhook, botToken, Some(buildDeletePayload(pendingPolicy)), options)

      case Command.Set(botToken, webhookUrl, secretToken, maxConnections, pendingPolicy) =>
        val preview = buildSetPayload(webhookUrl.asString, secretToken.masked, maxConnections, pendingPolicy)
        emitDryRun(ApiMethod.SetWebhook, botToken, Some(preview), options)

  private def emitDryRun(
    method: ApiMethod,
    botToken: BotToken,
    redactedPayload: Option[ujson.Value],
    options: GlobalOptions
  )(using term: Terminal, style: Palette): Either[CliError, Unit] =
    val endpoint = botToken.redactedEndpoint(method)
    options.outputMode match
      case OutputMode.Json   =>
        val json = ujson.Obj(
          "dry_run"  -> true,
          "method"   -> method.rpcName,
          "endpoint" -> endpoint,
          "payload"  -> redactedPayload.getOrElse(ujson.Null)
        )
        term.out(ujson.write(json, indent = 2))
      case OutputMode.Pretty =>
        term.out(s"${style.ok} ${style.bold("Dry run")} ${style.dash} no network requests sent.")
        term.out(s"  Endpoint : $endpoint")
        term.out(s"  Bot      : ${botToken.masked}")
        redactedPayload.foreach(payload => term.out(s"  Payload  : ${ujson.write(payload)}"))
    Right(())

  private def executeLive(
    command: Command,
    options: GlobalOptions
  )(using transport: HttpTransport, term: Terminal, style: Palette): Either[CliError, Unit] =
    command match
      case Command.GenerateSecret                                                        =>
        executeGenerateSecret(options)
      case Command.Info(botToken)                                                        =>
        executeLiveInfo(botToken, options)
      case Command.Delete(botToken, pendingPolicy)                                       =>
        executeLiveDelete(botToken, pendingPolicy, options)
      case Command.Set(botToken, webhookUrl, secretToken, maxConnections, pendingPolicy) =>
        executeLiveSet(botToken, webhookUrl, secretToken, maxConnections, pendingPolicy, options)

  private def executeLiveInfo(
    botToken: BotToken,
    options: GlobalOptions
  )(using transport: HttpTransport, term: Terminal, style: Palette): Either[CliError, Unit] =
    callTelegram(botToken, secretOpt = None, ApiMethod.GetWebhookInfo, HttpVerb.Get).flatMap {
      case (rawJson, envelope) =>
        decodeWebhookInfo(envelope).map { info =>
          options.outputMode match
            case OutputMode.Json   => term.out(ujson.write(rawJson, indent = 2))
            case OutputMode.Pretty => term.out(renderWebhookInfo("Webhook Status", info, style))
        }
    }

  private def executeLiveDelete(
    botToken: BotToken,
    pendingPolicy: PendingUpdatesPolicy,
    options: GlobalOptions
  )(using transport: HttpTransport, term: Terminal, style: Palette): Either[CliError, Unit] =
    callTelegram(
      botToken,
      secretOpt = None,
      ApiMethod.DeleteWebhook,
      HttpVerb.Post(buildDeletePayload(pendingPolicy))
    ).map { case (deleteRaw, delEnv) =>
      options.outputMode match
        case OutputMode.Json   => term.out(ujson.write(deleteRaw, indent = 2))
        case OutputMode.Pretty =>
          val desc = delEnv.description.getOrElse("Webhook was deleted")
          term.out(s"${style.ok} ${style.bold("Webhook deleted")} ($desc)")
    }

  private def executeLiveSet(
    botToken: BotToken,
    webhookUrl: WebhookUrl,
    secretToken: SecretToken,
    maxConnections: Option[MaxConnections],
    pendingPolicy: PendingUpdatesPolicy,
    options: GlobalOptions
  )(using transport: HttpTransport, term: Terminal, style: Palette): Either[CliError, Unit] =
    val payload = buildSetPayload(webhookUrl.asString, secretToken.reveal, maxConnections, pendingPolicy)

    for
      (setRaw, setEnv) <- callTelegram(botToken, Some(secretToken), ApiMethod.SetWebhook, HttpVerb.Post(payload))
      (infoRaw, infE)  <- callTelegram(botToken, Some(secretToken), ApiMethod.GetWebhookInfo, HttpVerb.Get)
      afterInfo        <- decodeWebhookInfo(infE)
    yield options.outputMode match
      case OutputMode.Json   =>
        term.out(ujson.write(ujson.Obj("set_webhook" -> setRaw, "webhook_info" -> infoRaw), indent = 2))
      case OutputMode.Pretty =>
        val desc = setEnv.description.getOrElse("Webhook was set")
        term.out(s"${style.ok} ${style.bold("Webhook configured")} ($desc)")
        term.out("")
        term.out(renderWebhookInfo("Verified Webhook Status", afterInfo, style))

  private def buildSetPayload(
    url: String,
    secretValue: String,
    maxConnections: Option[MaxConnections],
    pendingPolicy: PendingUpdatesPolicy
  ): ujson.Value =
    writeJs(
      SetWebhookRequest(
        url = url,
        secretToken = secretValue,
        maxConnections = maxConnections.map(_.toInt),
        dropPendingUpdates = Option.when(pendingPolicy == PendingUpdatesPolicy.Drop)(true)
      )
    )

  private def buildDeletePayload(pendingPolicy: PendingUpdatesPolicy): ujson.Value =
    writeJs(
      DeleteWebhookRequest(
        dropPendingUpdates = Option.when(pendingPolicy == PendingUpdatesPolicy.Drop)(true)
      )
    )

  private def callTelegram(
    botToken: BotToken,
    secretOpt: Option[SecretToken],
    method: ApiMethod,
    verb: HttpVerb
  )(using transport: HttpTransport): Either[CliError, (ujson.Value, TelegramEnvelope)] =
    def scrubSecrets(text: String): String =
      val step1 = botToken.scrub(text)
      secretOpt.fold(step1)(_.scrub(step1))

    transport.send(verb, botToken.apiUri(method)) match
      case Left(TransportError.Interrupted)         =>
        Left(CliError.Cancelled(s"Interrupted during ${method.rpcName}"))
      case Left(TransportError.TimedOut(detail))    =>
        Left(CliError.Network(method, NetworkFailureKind.TimedOut, scrubSecrets(detail)))
      case Left(TransportError.Unreachable(detail)) =>
        Left(CliError.Network(method, NetworkFailureKind.Unreachable, scrubSecrets(detail)))
      case Left(TransportError.Failed(detail))      =>
        Left(CliError.Network(method, NetworkFailureKind.Other, scrubSecrets(detail)))
      case Right(reply)                             =>
        Try {
          val raw      = ujson.read(reply.body)
          val envelope = read[TelegramEnvelope](raw)
          (raw, envelope)
        }.toEither match
          case Left(decodeErr)            =>
            Left(
              CliError.Protocol(
                method,
                reply.statusCode,
                s"Invalid JSON response from Telegram (${scrubSecrets(safeMessage(decodeErr))})"
              )
            )
          case Right((rawJson, envelope)) =>
            if reply.statusCode >= 200 && reply.statusCode < 300 && envelope.ok then Right((rawJson, envelope))
            else
              Left(
                CliError.TelegramApi(
                  method = method,
                  httpStatus = reply.statusCode,
                  errorCode = envelope.errorCode,
                  description = scrubSecrets(envelope.description.getOrElse(s"HTTP ${reply.statusCode}")),
                  retryAfter = envelope.retryAfter,
                  hasBotPrefix = botToken.startsWithBotPrefix
                )
              )

  private def decodeWebhookInfo(envelope: TelegramEnvelope): Either[CliError, WebhookInfo] =
    envelope.result match
      case None             =>
        Left(CliError.Protocol(ApiMethod.GetWebhookInfo, 200, "Missing 'result' object in getWebhookInfo response"))
      case Some(resultJson) =>
        Try(read[WebhookInfo](resultJson)).toEither.left.map(ex =>
          CliError.Protocol(ApiMethod.GetWebhookInfo, 200, safeMessage(ex))
        )

  private def logStatus(options: GlobalOptions, message: => String)(using term: Terminal): Unit =
    options.outputMode match
      case OutputMode.Pretty => term.err(message)
      case OutputMode.Json   => ()

  // ---------------------------------------------------------------------------
  // Formatting, ANSI Palette & Actionable Error Output
  // ---------------------------------------------------------------------------

  final case class Palette(colorEnabled: Boolean, unicodeEnabled: Boolean) derives CanEqual:

    private def wrap(code: String, text: String): String =
      if colorEnabled then s"\u001b[${code}m$text\u001b[0m" else text

    def bold(text: String): String   = wrap("1", text)
    def dim(text: String): String    = wrap("2", text)
    def green(text: String): String  = wrap("32", text)
    def yellow(text: String): String = wrap("33", text)
    def red(text: String): String    = wrap("31", text)
    def cyan(text: String): String   = wrap("36", text)
    def code(text: String): String   = cyan(text)

    val ok: String     = green(if unicodeEnabled then "✓" else "[OK]")
    val warn: String   = yellow(if unicodeEnabled then "⚠" else "[WARN]")
    val fail: String   = red(if unicodeEnabled then "✗" else "[ERR]")
    val bullet: String = if unicodeEnabled then "•" else "*"
    val dash: String   = if unicodeEnabled then "—" else "--"

  object Palette:

    def resolve(mode: ColorMode)(using env: EnvReader, term: Terminal): Palette =
      val noColorEnv = env.get("NO_COLOR").exists(_.nonEmpty)
      val dumbTerm   = env.get("TERM").exists(_.equalsIgnoreCase("dumb"))
      val color      = mode match
        case ColorMode.Never => false
        case ColorMode.Auto  => term.isInteractiveOutput && !noColorEnv && !dumbTerm
      Palette(colorEnabled = color, unicodeEnabled = term.supportsUnicode)

  private def renderWebhookInfo(title: String, info: WebhookInfo, style: Palette): String =
    val statusLine =
      if info.url.nonEmpty then style.green("Active")
      else style.yellow(s"Not configured ${style.dim("(bot idle or using long-polling)")}")

    val pendingLine =
      if info.pendingUpdateCount == 0 then "0"
      else style.yellow(info.pendingUpdateCount.toString)

    val lastErrorLine =
      (info.lastErrorDate, info.lastErrorMessage) match
        case (Some(epochSec), Some(msg)) =>
          style.red(s"${Instant.ofEpochSecond(epochSec)} ${style.dash} $msg")
        case (None, Some(msg))           =>
          style.red(msg)
        case _                           =>
          style.green("None")

    val syncErrorLine =
      info.lastSynchronizationErrorDate.map(ts => style.yellow(Instant.ofEpochSecond(ts).toString))

    val rows = List(
      Some(("Status", statusLine)),
      Some(("URL", if info.url.nonEmpty then info.url else style.dim("(none)"))),
      Some(("Pending updates", pendingLine)),
      info.maxConnections.map(mc => ("Max connections", mc.toString)),
      info.ipAddress.map(ip => ("IP address", ip)),
      Option.when(info.hasCustomCertificate)(("Custom cert", "true")),
      Option.when(info.allowedUpdates.nonEmpty)(("Allowed updates", info.allowedUpdates.mkString(", "))),
      Some(("Last error", lastErrorLine)),
      syncErrorLine.map(line => ("Last sync error", line))
    ).flatten

    val padWidth = rows.map(_._1.length).maxOption.getOrElse(0)
    val body     = rows.map { case (label, value) => s"  ${label.padTo(padWidth, ' ')} : $value" }
      .mkString("\n")

    s"${style.bold(title)}\n$body"

  private def renderError(err: CliError)(using term: Terminal, style: Palette): Unit =
    err match
      case CliError.Usage(message) =>
        term.err(s"${style.fail} $message")
        term.err(style.dim("Run with '--help' for usage examples."))

      case CliError.Validation(issues) =>
        term.err(s"${style.fail} ${style.bold("Invalid input:")}")
        issues.foreach { issue =>
          term.err(s"  ${style.bullet} ${style.code(issue.field)}: ${issue.reason}")
        }

      case CliError.Cancelled(reason) =>
        term.err(s"${style.warn} $reason")

      case CliError.Network(method, kind, reason) =>
        term.err(s"${style.fail} Network failure calling ${style.code(method.rpcName)}: $reason")
        val hint = kind match
          case NetworkFailureKind.TimedOut    =>
            "Request to api.telegram.org timed out; check your network/VPN connection and retry."
          case NetworkFailureKind.Unreachable =>
            "Could not reach api.telegram.org; check DNS and internet connectivity."
          case NetworkFailureKind.Other       =>
            "Verify network connectivity and local TLS trust store."
        term.err(s"  ${style.dim(s"Hint: $hint")}")

      case CliError.TelegramApi(method, status, errorCode, description, retryAfter, hasBotPrefix) =>
        val codeTag = errorCode.fold(s"HTTP $status")(c => s"HTTP $status / code $c")
        term.err(s"${style.fail} Telegram rejected ${style.code(method.rpcName)} ($codeTag): $description")
        telegramActionableHint(status, description, retryAfter, hasBotPrefix).foreach { hint =>
          term.err(s"  ${style.dim(s"Hint: $hint")}")
        }

      case CliError.Protocol(method, status, reason) =>
        term.err(s"${style.fail} Unexpected response from ${style.code(method.rpcName)} (HTTP $status): $reason")

  private def telegramActionableHint(
    status: Int,
    description: String,
    retryAfter: Option[Int],
    hasBotPrefix: Boolean
  ): Option[String] =
    val lower = description.toLowerCase(Locale.ROOT)
    (status, hasBotPrefix) match
      case (401 | 404, true)                             =>
        Some(s"$EnvBotToken starts with 'bot' - remove the leading 'bot' prefix and pass only '<digits>:<secret>'.")
      case (401 | 404, false)                            =>
        Some(s"Check $EnvBotToken - ensure the '<digits>:<secret>' token from @BotFather is complete and unrevoked.")
      case (429, _)                                      =>
        Some(
          retryAfter.fold("Rate limited by Telegram; wait a few seconds and retry.")(s =>
            s"Rate limited by Telegram; retry after $s second(s)."
          )
        )
      case (400, _) if lower.contains("secret_token")    =>
        Some(
          "Generate a valid secret token with: scala-cli run modules/lambda-ingest/scripts/webhook.scala -- generate-secret"
        )
      case (400, _) if lower.contains("https")           =>
        Some("Provide a public https:// endpoint (e.g. 'https://<id>.lambda-url.<region>.on.aws/').")
      case (400, _) if lower.contains("port")            =>
        Some("Use standard HTTPS (443) or one of the ports accepted by Telegram above.")
      case (400, _)
          if lower.contains("resolve host") || lower.contains("ip address") || lower.contains("ssl") || lower.contains(
            "certificate"
          ) =>
        Some("Ensure the webhook domain is publicly reachable (not localhost/private IP) with a valid TLS certificate.")
      case (400, _) if lower.contains("max_connections") =>
        Some("Adjust '--max-connections' to an integer accepted by Telegram (1-100).")
      case (s, _) if s >= 500                            =>
        Some("Telegram's API returned a transient server error; retry in a few seconds.")
      case _                                             =>
        None
