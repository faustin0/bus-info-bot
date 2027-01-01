import Dependencies.*
import org.scalajs.jsenv.nodejs.NodeJSEnv
import org.scalajs.linker.interface.OutputPatterns
import org.typelevel.sbt.tpolecat.*

inThisBuild(
  List(
    version                    := "0.1.0-SNAPSHOT",
    organization               := "dev.faustin0",
    developers                 := List(
      Developer("faustin0", "Fausto Di Natale", "", uri("https://github.com/faustin0"))
    ),
    homepage                   := Some(uri("https://github.com/faustin0/bus-info-bot")),
    licenses += License.MIT,
    pomIncludeRepository       := { _ => false },
    tpolecatDefaultOptionsMode := CiMode
  )
)

lazy val scala213Settings = Seq(
  scalaVersion := "2.13.18",
  addCompilerPlugin(("org.typelevel" %% "kind-projector" % kindProjectorV).cross(CrossVersion.full)),
  addCompilerPlugin("com.olegpy" %% "better-monadic-for" % betterMonadicForV),
  scalacOptions ++= Seq(
    "-feature",
    "-deprecation",
    "-unchecked",
    "-language:postfixOps",
    "-language:higherKinds",
    "-Xfatal-warnings"
  )
)

lazy val scala3CommonSettings = Seq(
  scalaVersion := "3.9.0"
)

lazy val scala3JsSettings = scala3CommonSettings ++ Seq(
  scalaJSUseMainModuleInitializer := false,
  scalaJSLinkerConfig ~= (_.withModuleKind(ModuleKind.ESModule)
    .withOutputPatterns(OutputPatterns.fromJSFile("index.mjs")))
)

lazy val root = (project in file("."))
  .disablePlugins(TpolecatPlugin)
  .aggregate(pollingBot, serverless)
  .settings(
    name           := "bus-info-bot",
    publish / skip := true
  )

lazy val serverless = (project in file("modules"))
  .disablePlugins(TpolecatPlugin)
  .aggregate(observability.js, observability.jvm, lambdaIngest, lambdaBot)
  .settings(
    name           := "serverless",
    publish / skip := true
  )

lazy val observability = crossProject(JSPlatform, JVMPlatform)
  .crossType(CrossType.Full)
  .in(file("modules/observability"))
  .enablePlugins(TpolecatPlugin)
  .settings(
    scala3CommonSettings,
    name := "observability",
    libraryDependencies ++= observabilityDependencies ++ observabilityTestDependencies
  )

lazy val pollingBot = Project("polling-bot", file("modules/polling-bot"))
  .disablePlugins(TpolecatPlugin)
  .enablePlugins(LauncherJarPlugin)
  .settings(
    scala213Settings,
    name                    := "polling-bot",
    executableScriptName    := "bus-info-bot",
    Test / fork             := true,
    Universal / packageName := "bus-info-bot",
    libraryDependencies ++= pollingBotDependencies ++ pollingBotTestDependencies
  )

lazy val lambdaIngest = Project("lambda-ingest", file("modules/lambda-ingest"))
  .enablePlugins(ScalaJSPlugin, TpolecatPlugin)
  .dependsOn(observability.js % "compile->compile;test->test")
  .settings(
    scala3JsSettings,
    name         := "lambda-ingest",
    Test / jsEnv := Def.uncached(
      new NodeJSEnv(
        NodeJSEnv
          .Config()
          .withArgs(List("--import", (baseDirectory.value / "src/test/js/register-aws-stub.mjs").toURI.toString))
      )
    ),
    libraryDependencies ++= lambdaIngestDependencies ++ lambdaIngestTestDependencies
  )

lazy val lambdaBot = Project("lambda-bot", file("modules/lambda-bot"))
  .enablePlugins(ScalaJSPlugin, TpolecatPlugin)
  .dependsOn(observability.js % "compile->compile;test->test")
  .settings(
    scala3JsSettings,
    name := "lambda-bot",
    libraryDependencies ++= lambdaBotDependencies ++ lambdaBotTestDependencies
  )
