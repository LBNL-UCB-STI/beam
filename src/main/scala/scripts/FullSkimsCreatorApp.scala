package scripts

import akka.actor.{ActorSystem, Terminated}
import beam.agentsim.infrastructure.geozone.{GeoIndex, TAZIndex}
import beam.agentsim.infrastructure.taz.TAZ
import beam.router.Modes.BeamMode
import beam.router.skim.ActivitySimSkimmer.ExcerptData
import beam.router.skim._
import beam.router.skim.core.{AbstractSkimmer, ODSkimmer}
import beam.router.skim.urbansim.{
  ActivitySimOmxWriter,
  ActivitySimZarrWriter,
  BackgroundFullSkimsCreator,
  SkimsProvenanceMetadata
}
import beam.router.{FreeFlowTravelTime, LinkTravelTimeContainer}
import beam.sim.config.BeamExecutionConfig
import beam.sim.{BeamHelper, BeamServices}
import beam.utils.csv.GenericCsvReader
import beam.utils.{DateUtils, ProfilingUtils}
import com.google.inject.Injector
import org.matsim.core.scenario.MutableScenario
import scopt.OParser

import com.typesafe.config.ConfigFactory

import java.io.{BufferedWriter, Closeable, File}
import java.nio.file.Path
import scala.collection.SortedSet
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

/**
  * This app generates full OD skims
  *
  * See more details at https://github.com/LBNL-UCB-STI/beam/issues/3193
  *
  * Example of parameters usage:
  * --configPath - path to a config (test/input/beamville/beam.conf)
  * --input - (optional) input csv file which contains origin, destination, and mode (test/input/beamville/input.csv)
  * --output - the resulting file path (test/input/beamville/output.csv)
  * --linkstatsPath - (optional) path to linkstats file (test/input/beamville/linkstats.csv)
  * --ODSkimsPath - (optional) path to existing skims file (test/input/beamville/odskims.csv)
  * --parallelism 2
  *
  * If `ODSkimsPath` is provided and contains non-zero values for desired OD pair with desired mode then skims are returned from that file,
  * otherwise they will be calculated.
  *
  * Note that all csv files can automatically use gzip compression if specified with `csv.gz` extension
  * for example "--input test/input/beamville/input.csv.gz"
  *
  * Run with gradle:
  * ./gradlew execute -PmainClass=scripts.FullSkimsCreatorApp -PappArgs=["'--configPath', 'test/input/beamville/beam-with-fullActivitySimBackgroundSkims.conf', '--output', 'output.csv', '--input', 'input.csv', '--ODSkimsPath', 'ODSkimsBeamville.csv',  '--linkstatsPath', '0.linkstats.csv'"]
  */
object FullSkimsCreatorApp extends App with BeamHelper {

  case class InputParameters(
    configPath: Path = null,
    input: Option[Path] = None,
    output: Path = java.nio.file.Paths.get("output/full-skims.csv.gz"),
    linkstatsPath: Option[Path] = None,
    ODSkimsPath: Option[Path] = None,
    parallelism: Int = 0, // 0 = auto-scale (80% of CPUs), >0 = use exact number
    // Additional CLI overrides for backgroundODSkimsCreator config
    routerType: Option[String] = None,
    skimsGeoType: Option[String] = None,
    skimsKind: Option[String] = None,
    peakHours: Option[String] = None,
    modesToBuild: Option[String] = None,
    directory2: Option[Path] = None,
    generateReturnTrips: Option[Boolean] = None,
    bifurcateTolls: Option[Boolean] = None,
    tollFilePath: Option[Path] = None
  )

  case class ODRow(origin: GeoUnit.TAZ, destination: GeoUnit.TAZ)

  private val parser = {
    val builder = OParser.builder[InputParameters]
    import builder._

    def fileValidator(file: File): Either[String, Unit] =
      if (file.isFile) success
      else failure(s"$file does not exist")

    def dirOrFileValidator(file: File): Either[String, Unit] =
      if (file.exists()) success
      else failure(s"$file does not exist")

    OParser.sequence(
      programName("FullSkimsCreator"),
      opt[File]("configPath")
        .validate(fileValidator)
        .action((x, c) => c.copy(configPath = x.toPath))
        .text("Beam config path"),
      opt[File]("config")
        .validate(fileValidator)
        .action((x, c) => c.copy(configPath = x.toPath))
        .text("Beam config path (alias for --configPath)"),
      opt[File]("input")
        .validate(fileValidator)
        .action((x, c) => c.copy(input = Some(x.toPath)))
        .text("input csv file path"),
      opt[File]("output")
        .action((x, c) => c.copy(output = x.toPath))
        .text("output csv file path (default: output/full-skims.csv.gz)"),
      opt[File]("linkstatsPath")
        .validate(fileValidator)
        .action((x, c) => c.copy(linkstatsPath = Some(x.toPath)))
        .text("linkstats file path in csv.gz format"),
      opt[File]("ODSkimsPath")
        .validate(fileValidator)
        .action((x, c) => c.copy(ODSkimsPath = Some(x.toPath)))
        .text("OD Skims file path"),
      opt[Int]("parallelism").action((x, c) => c.copy(parallelism = x)).text("Parallelism level"),
      opt[String]("routerType")
        .action((x, c) => c.copy(routerType = Some(x)))
        .text("Router type: r5 or r5+gh (default: from config)"),
      opt[String]("skimsGeoType")
        .action((x, c) => c.copy(skimsGeoType = Some(x)))
        .text("Skims geo type: taz or h3 (default: from config)"),
      opt[String]("skimsKind")
        .action((x, c) => c.copy(skimsKind = Some(x)))
        .text("Skims kind: od, activitySim, activitySimOmx, or activitySimZarr (default: from config)"),
      opt[String]("peakHours")
        .action((x, c) => c.copy(peakHours = Some(x)))
        .text("Peak hours comma-separated, e.g., 8.5,17.5 (default: from config)"),
      opt[String]("modesToBuild")
        .action((x, c) => c.copy(modesToBuild = Some(x)))
        .text("Modes to build: drive, walk, transit, or combinations like drive,walk (default: from config)"),
      opt[File]("directory2")
        .validate(dirOrFileValidator)
        .action((x, c) => c.copy(directory2 = Some(x.toPath)))
        .text("Secondary R5 directory path for dual routing"),
      opt[Boolean]("generateReturnTrips")
        .action((x, c) => c.copy(generateReturnTrips = Some(x)))
        .text(
          "Generate return trips for drive-transit (walk-transit-drive): true/false (default: true if drive-transit or drive+transit)"
        ),
      opt[Boolean]("bifurcateTolls")
        .action((x, c) => c.copy(bifurcateTolls = Some(x)))
        .text(
          "Bifurcate auto routing into toll-free (SOV) and toll-permitted (SOVTOLL) passes: true/false (default: true for ActivitySim skims)"
        ),
      opt[File]("tollFilePath")
        .validate(fileValidator)
        .action((x, c) => c.copy(tollFilePath = Some(x.toPath)))
        .text("Toll prices file path (csv/dat) for toll calculator"),
      checkConfig { c =>
        if (c.configPath == null) failure("Missing required option --configPath (or --config)")
        else success
      }
    )
  }

  def toCsvRow(rec: java.util.Map[String, String], tazMap: Map[String, GeoUnit.TAZ]): ODRow =
    ODRow(tazMap(rec.get("origin")), tazMap(rec.get("destination")))

  def toCsvSkimRow(rec: java.util.Map[String, String]): ExcerptData =
    ExcerptData(
      timePeriodString = rec.get("timePeriod"),
      pathType = ActivitySimPathType.fromString(rec.get("pathType")).getOrElse(ActivitySimPathType.DRV_COM_WLK),
      fleetName = rec.getOrDefault("fleetName", ""),
      originId = rec.get("origin"),
      destinationId = rec.get("destination"),
      weightedTotalTime = rec.get("TIME_minutes").toDouble,
      weightedTotalInVehicleTime = rec.get("TOTIVT_IVT_minutes").toDouble,
      weightedTotalFareInCents = rec.get("VTOLL_FAR").toDouble,
      weightedDistance = rec.get("DIST_meters").toDouble,
      weightedWalkAccess = rec.get("WACC_minutes").toDouble,
      weightedWalkAuxiliary = rec.get("WAUX_minutes").toDouble,
      weightedWalkEgress = rec.get("WEGR_minutes").toDouble,
      weightedWaitInitial = rec.getOrDefault("IWAIT_minutes", "0").toDouble,
      weightedWaitTransfer = rec.getOrDefault("XWAIT_minutes", "0").toDouble,
      weightedDriveTimeInMinutes = rec.get("DTIM_minutes").toDouble,
      weightedDriveDistanceInMeters = rec.get("DDIST_meters").toDouble,
      weightedKeyInVehicleTimeInMinutes = rec.get("KEYIVT_minutes").toDouble,
      weightedFerryInVehicleTimeInMinutes = rec.get("FERRYIVT_minutes").toDouble,
      weightedTransitBoardingsCount = rec.get("BOARDS").toDouble,
      weightedCost = Option(rec.get("WeightedCost")).map(_.toDouble).getOrElse(0.0d),
      failedTrips = Option(rec.get("failedTrips")).orElse(Option(rec.get("FailedTrips"))).map(_.toInt).getOrElse(0),
      completedTrips =
        Option(rec.get("completedTrips")).orElse(Option(rec.get("CompletedTrips"))).map(_.toInt).getOrElse(0),
      debugText = rec.get("DEBUG_TEXT"),
      weightedBridgeTollInCents = Option(rec.get("BTOLL_cents")).map(_.toDouble).getOrElse(0.0),
      weightedValueTollInCents = Option(rec.get("VTOLL_cents")).map(_.toDouble).getOrElse(0.0)
    )

  private def readInputCsv(csvPath: String, tazMap: Map[String, GeoUnit.TAZ]): Vector[ODRow] = {
    val (iter: Iterator[ODRow], toClose: Closeable) =
      GenericCsvReader.readAs[ODRow](csvPath, toCsvRow(_, tazMap), _ => true)
    try {
      iter.toVector
    } finally {
      toClose.close()
    }
  }

  private def readSkimsCsv(csvPath: String): Vector[ExcerptData] = {
    val (iter: Iterator[ExcerptData], toClose: Closeable) =
      GenericCsvReader.readAs[ExcerptData](csvPath, toCsvSkimRow, _.weightedTotalTime > 0)
    try {
      iter.toVector
    } finally {
      toClose.close()
    }
  }

  private def tazUnitToTAZ(taz: GeoUnit.TAZ): TAZ = new TAZ(taz.id, taz.center, taz.areaInSquareMeters)

  OParser.parse(parser, args, InputParameters()) match {
    case Some(params) =>
      implicit val ec = ExecutionContext.global
      try {
        runWithParams(params).onComplete {
          case scala.util.Success(_) =>
            logger.info("FullSkimsCreatorApp completed successfully")
            System.exit(0)
          case scala.util.Failure(ex) =>
            logger.error("FullSkimsCreatorApp failed", ex)
            System.exit(1)
        }
      } catch {
        case e: Throwable =>
          e.printStackTrace()
          System.exit(-1)
      }
    case _ =>
      logger.error("Could not process parameters")
  }

  def runWithParams(params: InputParameters): Future[Terminated] = {
    val manualArgs = Array[String]("--config", params.configPath.toString)
    val (_, baseConfig) = prepareConfig(manualArgs, isConfigArgRequired = true)

    // Build CLI overrides for backgroundODSkimsCreator config
    val cliOverrides = buildCliOverrides(params)
    val config = if (cliOverrides.nonEmpty) {
      val overrideConfig = ConfigFactory.parseString(cliOverrides)
      overrideConfig.withFallback(baseConfig).resolve()
    } else {
      baseConfig
    }

    val beamExecutionConfig: BeamExecutionConfig = setupBeamWithConfig(config)
    val (scenarioBuilt, beamScenario, _) = buildBeamServicesAndScenario(
      beamExecutionConfig.beamConfig,
      beamExecutionConfig.matsimConfig
    )
    val scenario: MutableScenario = scenarioBuilt
    val injector: Injector = buildInjector(config, beamExecutionConfig.beamConfig, scenario, beamScenario)
    implicit val actorSystem: ActorSystem = injector.getInstance(classOf[ActorSystem])
    implicit val ec = actorSystem.dispatcher
    val beamServices: BeamServices = injector.getInstance(classOf[BeamServices])
    runWithServices(beamServices, params).flatMap { _ =>
      logger.info("Terminating actorSystem")
      actorSystem.terminate()
    }
  }

  case class ResolvedSkimModes(
    activeBeamModes: Seq[BeamMode],
    withTransit: Boolean,
    buildDirectWalkRoute: Boolean,
    buildDirectCarRoute: Boolean,
    generateReturnTrips: Boolean,
    bifurcateTolls: Boolean,
    canonicalModesBuilt: String
  )

  def resolveSkimModes(
    modesToBuildDrive: Boolean,
    modesToBuildWalk: Boolean,
    modesToBuildTransit: Boolean,
    hasDriveTransit: Boolean,
    skimsKind: String,
    explicitGenerateReturnTrips: Option[Boolean],
    explicitBifurcateTolls: Option[Boolean]
  ): ResolvedSkimModes = {
    val isActivitySim =
      skimsKind == "activitySim" || skimsKind == "activitySimOmx" || skimsKind == "activitySimZarr" || skimsKind == "zarr"
    val generateReturnTrips = explicitGenerateReturnTrips.getOrElse {
      hasDriveTransit || (modesToBuildDrive && modesToBuildTransit)
    }
    val bifurcateTolls = explicitBifurcateTolls.getOrElse {
      isActivitySim && modesToBuildDrive
    }
    val modeSet = scala.collection.mutable.SortedSet.empty[String]
    if (modesToBuildDrive) modeSet += "drive"
    if (modesToBuildWalk) modeSet += "walk"
    if (modesToBuildTransit) modeSet += "transit"
    if (hasDriveTransit) modeSet += "drive_transit"

    val modes = scala.collection.mutable.ArrayBuffer.empty[BeamMode]
    if (modesToBuildDrive || hasDriveTransit) modes += BeamMode.CAR
    if (modesToBuildWalk || modesToBuildTransit) modes += BeamMode.WALK
    if (modes.isEmpty) modes ++= Seq(BeamMode.CAR, BeamMode.WALK)

    ResolvedSkimModes(
      activeBeamModes = modes.toSeq,
      withTransit = modesToBuildTransit || hasDriveTransit,
      buildDirectWalkRoute = modesToBuildWalk,
      buildDirectCarRoute = modesToBuildDrive,
      generateReturnTrips = generateReturnTrips,
      bifurcateTolls = bifurcateTolls,
      canonicalModesBuilt = modeSet.mkString(",")
    )
  }

  def buildCliOverrides(params: InputParameters): String = {
    val overrides = new StringBuilder()
    val prefix = "beam.urbansim.backgroundODSkimsCreator"

    params.routerType.foreach { v =>
      overrides.append(s"""$prefix.routerType = "$v"\n""")
    }
    params.skimsGeoType.foreach { v =>
      overrides.append(s"""$prefix.skimsGeoType = "$v"\n""")
    }
    params.skimsKind.foreach { v =>
      overrides.append(s"""$prefix.skimsKind = "$v"\n""")
    }
    params.peakHours.foreach { v =>
      // peakHours is a list, e.g., "8.5,17.5" -> [8.5, 17.5]
      val hours = v.split(",").map(_.trim).mkString("[", ", ", "]")
      overrides.append(s"$prefix.peakHours = $hours\n")
    }
    params.modesToBuild.foreach { v =>
      // modesToBuild is comma-separated, e.g., "drive,walk", "transit", or "drive_transit"
      val modes = v.split(",").map(_.trim.toLowerCase).filter(_.nonEmpty).toSet
      val drive = modes.contains("drive")
      val walk = modes.contains("walk")
      val transit = modes.contains("transit")
      overrides.append(s"$prefix.modesToBuild.drive = $drive\n")
      overrides.append(s"$prefix.modesToBuild.walk = $walk\n")
      overrides.append(s"$prefix.modesToBuild.transit = $transit\n")
    }
    params.directory2.foreach { v =>
      overrides.append(s"""beam.routing.r5.directory2 = "${v.toString}"\n""")
    }
    params.tollFilePath.foreach { v =>
      overrides.append(s"""beam.agentsim.toll.filePath = "${v.toString}"\n""")
    }

    // FullSkimsCreatorApp only creates OD/ActivitySim skims; disable emissions checks
    overrides.append("beam.agentsim.agents.vehicles.emissions.skims = false\n")
    overrides.append("beam.agentsim.agents.vehicles.emissions.events = false\n")

    overrides.toString()
  }

  def runWithServices(beamServices: BeamServices, params: InputParameters)(implicit actorSystem: ActorSystem) = {
    val maxHour = DateUtils.getMaxHour(beamServices.beamConfig)
    val timeBinSizeInSeconds = beamServices.beamConfig.beam.agentsim.timeBinSize
    val travelTime = params.linkstatsPath match {
      case Some(path) => new LinkTravelTimeContainer(path.toString, timeBinSizeInSeconds, maxHour)
      case None       => new FreeFlowTravelTime
    }

    val tazTreeMap = beamServices.beamScenario.tazTreeMapForASimSkimmer
    val orderedTazIds: Seq[String] = tazTreeMap.orderedTazIds
    val tazMap: Map[String, GeoUnit.TAZ] = tazTreeMap.getTAZs
      .map(taz => taz.tazId.toString -> GeoUnit.TAZ(taz.tazId.toString, taz.coord, taz.areaInSquareMeters))
      .toMap
    val orderedGeoUnits: Vector[GeoUnit.TAZ] = orderedTazIds.flatMap(tazMap.get).toVector

    val odRows = params.input match {
      case Some(path) => readInputCsv(path.toString, tazMap)
      case None =>
        orderedGeoUnits.flatMap { origin =>
          orderedGeoUnits.map { destination =>
            ODRow(origin, destination)
          }
        }
    }
    val ODs: Array[(GeoIndex, GeoIndex)] = odRows.map { row =>
      (TAZIndex(tazUnitToTAZ(row.origin)), TAZIndex(tazUnitToTAZ(row.destination)))
    }.toArray

    // "indexing" existing skims by originId
    val existingSkims: Map[(String, String), Vector[ExcerptData]] =
      params.ODSkimsPath
        .map(path => readSkimsCsv(path.toString))
        .getOrElse(Vector.empty)
        .groupBy(data => (data.originId, data.destinationId))

    val backgroundODSkimsCreatorConfig = beamServices.beamConfig.beam.urbansim.backgroundODSkimsCreator
    val parallelismInfo =
      if (params.parallelism > 0) s"${params.parallelism} (explicit)" else "auto-scale (80% of CPUs)"
    logger.info(s"Parallelism: $parallelismInfo")

    val modesSet = params.modesToBuild
      .map(_.split(",").map(_.trim.toLowerCase).filter(_.nonEmpty).toSet)
      .getOrElse(Set.empty)
    val resolvedModes = resolveSkimModes(
      modesToBuildDrive = backgroundODSkimsCreatorConfig.modesToBuild.drive,
      modesToBuildWalk = backgroundODSkimsCreatorConfig.modesToBuild.walk,
      modesToBuildTransit = backgroundODSkimsCreatorConfig.modesToBuild.transit,
      hasDriveTransit = modesSet.contains("drive_transit"),
      skimsKind = backgroundODSkimsCreatorConfig.skimsKind,
      explicitGenerateReturnTrips = params.generateReturnTrips,
      explicitBifurcateTolls = params.bifurcateTolls
    )

    if (resolvedModes.withTransit && !resolvedModes.activeBeamModes.contains(BeamMode.CAR)) {
      logger.info(
        "modesToBuild enables transit without drive_transit/drive; Stage 1 will build walk-access transit (WLK_*_WLK) only. Include 'drive_transit' to build DRV_*_WLK and WLK_*_DRV."
      )
    }

    val skimsKind = backgroundODSkimsCreatorConfig.skimsKind
    val shouldGenerateReturnTrips = resolvedModes.generateReturnTrips
    val shouldBifurcateTolls = resolvedModes.bifurcateTolls
    val canonicalModesBuilt = resolvedModes.canonicalModesBuilt

    val canonicalPeakHours = BackgroundFullSkimsCreator
      .getPeakHoursFromConfig(beamServices)
      .map(h => if (h == h.toLong.toDouble) f"${h.toLong}.0" else h.toString)
      .mkString(",")

    val provenanceMetadata = SkimsProvenanceMetadata(
      skimsKind = skimsKind,
      routerType = backgroundODSkimsCreatorConfig.routerType,
      skimsGeoType = backgroundODSkimsCreatorConfig.skimsGeoType,
      peakHours = canonicalPeakHours,
      modesBuilt = canonicalModesBuilt,
      bifurcateTolls = shouldBifurcateTolls,
      generateReturnTrips = shouldGenerateReturnTrips,
      tazCount = beamServices.beamScenario.tazTreeMapForASimSkimmer.orderedTazIds.size
    )

    val skimmer = createSkimmer(beamServices, odRows, existingSkims, Some(provenanceMetadata))

    implicit val ec = actorSystem.dispatcher

    val skimsCreator = new BackgroundFullSkimsCreator(
      beamServices = beamServices,
      beamScenario = beamServices.beamScenario,
      ODs = ODs,
      abstractSkimmer = skimmer,
      travelTime = travelTime,
      beamModes = resolvedModes.activeBeamModes,
      withTransit = resolvedModes.withTransit,
      buildDirectWalkRoute = resolvedModes.buildDirectWalkRoute,
      buildDirectCarRoute = resolvedModes.buildDirectCarRoute,
      calculationTimeoutHours = backgroundODSkimsCreatorConfig.calculationTimeoutHours,
      parallelism = params.parallelism,
      generateReturnTrips = shouldGenerateReturnTrips,
      bifurcateTolls = shouldBifurcateTolls
    )

    skimsCreator.start()

    skimsCreator.getResult.map(skimmer => {
      logger.info("Got populated skimmer")
      skimmer.abstractSkimmer.writeToDisk(params.output.toString)
      logger.info("Stopping skimsCreator")
      skimsCreator.stop()
    })
  }

  def createSkimmer(
    beamServices: BeamServices,
    rows: Vector[ODRow],
    existingSkims: Map[(String, String), Vector[ExcerptData]],
    provenanceMetadata: Option[SkimsProvenanceMetadata] = None
  ): AbstractSkimmer = {
    beamServices.beamConfig.beam.urbansim.backgroundODSkimsCreator.skimsKind match {
      case "od"             => createOdSkimmer(beamServices, rows)
      case "activitySim"    => createActivitySimSkimmer(beamServices, rows, existingSkims)
      case "activitySimOmx" => createActivitySimOmxSkimmer(beamServices, rows, existingSkims, provenanceMetadata)
      case "activitySimZarr" | "zarr" =>
        createActivitySimZarrSkimmer(beamServices, rows, existingSkims, provenanceMetadata)
      case skimsKind =>
        throw new IllegalArgumentException(
          s"Unexpected skims kind ($skimsKind)"
        )
    }
  }

  def createActivitySimSkimmer(
    beamServices: BeamServices,
    rows: Vector[ODRow],
    existingSkims: Map[(String, String), Vector[ExcerptData]]
  ): ActivitySimSkimmer =
    new ActivitySimSkimmer(beamServices.matsimServices, beamServices.beamScenario, beamServices.beamConfig) {

      override def writeToDisk(filePath: String): Unit = {
        ProfilingUtils.timed(s"writeFullSkims", v => logger.info(v)) {
          var writer: BufferedWriter = null
          try {
            writer = org.matsim.core.utils.io.IOUtils.getBufferedWriter(filePath)
            writer.write(ExcerptData.csvHeader)
            writer.write("\n")
            val skimSnapshot = currentSkimView

            ProfilingUtils.timed("Writing skims for time periods for all pathTypes", x => logger.info(x)) {
              rows.foreach { case ODRow(origin, destination) =>
                existingSkims.get((origin.id, destination.id)) match {
                  case Some(skims) =>
                    skims.foreach(s => writer.write(s.toCsvString))
                  case None =>
                    getExcerptDataForOD(origin, destination, skimSnapshot).foreach { excerptData =>
                      writer.write(excerptData.toCsvString)
                    }
                }
              }
            }
          } catch {
            case NonFatal(ex) =>
              logger.error(s"Could not write skim in '$filePath': ${ex.getMessage}", ex)
          } finally {
            if (null != writer)
              writer.close()
          }

          logger.info(s"Written UrbanSim peak skims to $filePath")
        }
      }
    }

  def createActivitySimOmxSkimmer(
    beamServices: BeamServices,
    rows: Vector[ODRow],
    existingSkims: Map[(String, String), Vector[ExcerptData]],
    provenanceMetadata: Option[SkimsProvenanceMetadata] = None
  ): ActivitySimSkimmer =
    new ActivitySimSkimmer(beamServices.matsimServices, beamServices.beamScenario, beamServices.beamConfig) {

      override def writeToDisk(filePath: String): Unit = {
        val geoUnits: Seq[String] = beamServices.beamScenario.tazTreeMapForASimSkimmer.orderedTazIds
        val skimSnapshot = currentSkimView
        val skimData = rows.view.flatMap { case ODRow(origin, destination) =>
          existingSkims.get((origin.id, destination.id)) match {
            case Some(skims) => skims
            case None        => getExcerptDataForOD(origin, destination, skimSnapshot)
          }
        }.iterator
        ProfilingUtils.timed(s"writeFullOmxSkims", v => logger.info(v)) {
          ActivitySimOmxWriter.writeToOmx(filePath, skimData, geoUnits, provenanceMetadata)
        }
        logger.info("Written {} x {} OMX file to {}", geoUnits.size, geoUnits.size, filePath)
      }
    }

  def createActivitySimZarrSkimmer(
    beamServices: BeamServices,
    rows: Vector[ODRow],
    existingSkims: Map[(String, String), Vector[ExcerptData]],
    provenanceMetadata: Option[SkimsProvenanceMetadata] = None
  ): ActivitySimSkimmer =
    new ActivitySimSkimmer(beamServices.matsimServices, beamServices.beamScenario, beamServices.beamConfig) {

      override def writeToDisk(filePath: String): Unit = {
        val geoUnits: Seq[String] = beamServices.beamScenario.tazTreeMapForASimSkimmer.orderedTazIds
        val skimSnapshot = currentSkimView
        val skimData = rows.view.flatMap { case ODRow(origin, destination) =>
          existingSkims.get((origin.id, destination.id)) match {
            case Some(skims) => skims
            case None        => getExcerptDataForOD(origin, destination, skimSnapshot)
          }
        }.iterator
        ProfilingUtils.timed(s"writeFullZarrSkims", v => logger.info(v)) {
          ActivitySimZarrWriter.writeToZarr(filePath, skimData, geoUnits, provenanceMetadata)
        }
        logger.info("Written {} x {} Zarr directory to {}", geoUnits.size, geoUnits.size, filePath)
      }
    }

  def createOdSkimmer(beamServices: BeamServices, rows: Vector[ODRow]): ODSkimmer =
    new ODSkimmer(beamServices.matsimServices, beamServices.beamScenario, beamServices.beamConfig) {
      lazy val hours = BackgroundFullSkimsCreator.getPeakHoursFromConfig(beamServices)
      lazy val uniqueTimeBins: Seq[Int] = hours.map(math.round(_).toInt)

      override def writeToDisk(filePath: String): Unit = {
        ProfilingUtils.timed(s"writeFullSkims", v => logger.info(v)) {
          var writer: BufferedWriter = null
          try {
            writer = org.matsim.core.utils.io.IOUtils.getBufferedWriter(filePath)
            writer.write(skimFileHeader + "\n")
            val skimSnapshot = currentSkimSnapshot

            rows.foreach { case ODRow(origin, destination) =>
              BeamMode.allModes.foreach { beamMode =>
                writeSkimRow(writer, uniqueTimeBins, origin, destination, beamMode, "", skimSnapshot)
              }
            }
          } catch {
            case NonFatal(ex) =>
              logger.error(s"Could not write skim in '$filePath': ${ex.getMessage}", ex)
          } finally {
            if (null != writer)
              writer.close()
          }
          logger.info(s"Written UrbanSim peak skims for hours $hours to $filePath")
        }
      }
    }
}
