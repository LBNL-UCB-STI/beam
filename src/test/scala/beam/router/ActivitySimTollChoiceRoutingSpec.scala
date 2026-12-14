package beam.router

import akka.actor.{ActorRef, ActorSystem}
import akka.testkit.{ImplicitSender, TestActorRef, TestKit}
import beam.agentsim.agents.PersonAgent
import beam.agentsim.agents.vehicles.BeamVehicleType
import beam.agentsim.agents.vehicles.VehicleProtocol.StreetVehicle
import beam.agentsim.events.SpaceTime
import beam.router.BeamRouter._
import beam.router.Modes.BeamMode
import beam.router.Modes.BeamMode.{CAR, CAR_HOV2, WALK}
import beam.router.gtfs.FareCalculator
import beam.router.gtfs.FareCalculator.BeamFareSegment
import beam.router.osm.TollCalculator
import beam.router.r5.{DefaultNetworkCoordinator, R5Parameters}
import beam.router.skim.ActivitySimPathType
import beam.sim.common.GeoUtilsImpl
import beam.sim.config.BeamConfig
import beam.sim.population.{AttributesOfIndividual, HouseholdAttributes}
import beam.sim.{BeamHelper, BeamScenario}
import beam.utils.NetworkHelperImpl
import beam.utils.TestConfigUtils.testConfig
import com.typesafe.config.ConfigValueFactory
import org.matsim.api.core.v01.{Coord, Id, Scenario}
import org.matsim.core.api.experimental.events.EventsManager
import org.matsim.core.config.ConfigUtils
import org.matsim.core.controler.OutputDirectoryHierarchy
import org.matsim.core.population.PopulationUtils
import org.matsim.core.scenario.ScenarioUtils
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito._
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

import scala.concurrent.duration._
import scala.language.postfixOps

class ActivitySimTollChoiceRoutingSpec
    extends TestKit(
      ActorSystem("ActivitySimTollChoiceRoutingSpec", testConfig("test/input/beamville/beam.conf").resolve())
    )
    with AnyWordSpecLike
    with Matchers
    with BeamHelper
    with ImplicitSender
    with BeforeAndAfterAll {

  private var router: ActorRef = _
  private var ghRouter: ActorRef = _
  private var networkCoordinator: DefaultNetworkCoordinator = _
  private var scenario: Scenario = _
  private var beamScenario: BeamScenario = _
  private var fareCalculator: FareCalculator = _
  private var tollCalculator: TollCalculator = _

  private val time = 3000
  private val origin = new Location(166027.034662, 2208.12088093)
  private val destination = new Location(168255.58799, 2208.08034995)

  override def beforeAll(): Unit = {
    val beamConfig = BeamConfig(system.settings.config)
    beamScenario = loadScenario(beamConfig)
      .copy(fuelTypePrices = Map().withDefaultValue(0.0))

    scenario = ScenarioUtils.createScenario(ConfigUtils.createConfig())
    networkCoordinator = DefaultNetworkCoordinator(beamConfig)
    networkCoordinator.loadNetwork()
    networkCoordinator.convertFrequenciesToTrips(networkCoordinator.transportNetwork)

    val networkHelper = new NetworkHelperImpl(networkCoordinator.network)
    fareCalculator = mock(classOf[FareCalculator])
    when(fareCalculator.getFareSegments(any(), any(), any(), any(), any())).thenReturn(Vector[BeamFareSegment]())
    tollCalculator = new TollCalculator(beamConfig)

    router = system.actorOf(
      BeamRouter.props(
        beamScenario,
        networkCoordinator.transportNetwork,
        networkCoordinator.network,
        networkHelper,
        new GeoUtilsImpl(beamConfig),
        fareCalculator,
        tollCalculator,
        eventsManager = mock(classOf[EventsManager]),
        ioController = mock(classOf[OutputDirectoryHierarchy])
      )
    )

    val ghConfig = BeamConfig(
      system.settings.config.withValue("beam.routing.carRouter", ConfigValueFactory.fromAnyRef("staticGH"))
    )
    ghRouter = system.actorOf(
      BeamRouter.props(
        beamScenario.copy(beamConfig = ghConfig),
        networkCoordinator.transportNetwork,
        networkCoordinator.network,
        networkHelper,
        new GeoUtilsImpl(ghConfig),
        fareCalculator,
        tollCalculator,
        eventsManager = mock(classOf[EventsManager]),
        ioController = mock(classOf[OutputDirectoryHierarchy])
      )
    )
  }

  private def carVehicle(id: String = "car"): StreetVehicle =
    StreetVehicle(
      Id.createVehicleId(id),
      Id.create("beamVilleCar", classOf[BeamVehicleType]),
      new SpaceTime(new Coord(origin.getX, origin.getY), time),
      CAR,
      asDriver = true,
      needsToCalculateCost = true
    )

  private def bodyVehicle: StreetVehicle =
    StreetVehicle(
      Id.createVehicleId("body"),
      Id.create("BODY-TYPE-DEFAULT", classOf[BeamVehicleType]),
      new SpaceTime(new Coord(origin.getX, origin.getY), time),
      WALK,
      asDriver = true,
      needsToCalculateCost = false
    )

  private def personAttributes(vot: Double): AttributesOfIndividual =
    AttributesOfIndividual(
      HouseholdAttributes.EMPTY,
      None,
      isMale = true,
      Vector(CAR),
      Seq.empty,
      valueOfTime = vot,
      None,
      None
    )

  "RoutingRequest.timeValueOfMoney" should {
    "use TollChoice constants when present and fall back to agent VOT when None" in {
      val baseReq = RoutingRequest(
        origin,
        destination,
        time,
        withTransit = false,
        streetVehicles = Vector(carVehicle()),
        attributesOfIndividual = Some(personAttributes(vot = 20.0)),
        triggerId = 0
      )
      baseReq.timeValueOfMoney shouldBe (3600.0 / 20.0) +- 1e-9
      baseReq
        .copy(tollChoice = Some(TollChoice.Toll))
        .timeValueOfMoney shouldBe (3600.0 / TollChoice.FastestVot) +- 1e-9
      baseReq
        .copy(tollChoice = Some(TollChoice.Free))
        .timeValueOfMoney shouldBe (3600.0 / TollChoice.AvoidTollVot) +- 1e-9
    }
  }

  "RoutingWorker" should {
    "bypass staticGH and nativeCCH for TollChoice.Free car requests and fall back to R5" in {
      val workerRef = TestActorRef(
        new RoutingWorker(
          R5Parameters(
            beamScenario.beamConfig,
            networkCoordinator.transportNetwork,
            beamScenario.vehicleTypes,
            beamScenario.fuelTypePrices,
            beamScenario.ptFares,
            new GeoUtilsImpl(beamScenario.beamConfig),
            beamScenario.dates,
            new NetworkHelperImpl(networkCoordinator.network),
            fareCalculator,
            tollCalculator
          ),
          None
        )
      )
      val freeReq = RoutingRequest(
        origin,
        destination,
        time,
        withTransit = false,
        streetVehicles = Vector(carVehicle()),
        attributesOfIndividual = Some(personAttributes(vot = TollChoice.FastestVot)),
        tollChoice = Some(TollChoice.Free),
        triggerId = 0
      )
      workerRef.underlyingActor.calcCarGhRoute(freeReq) shouldBe None
      workerRef.underlyingActor.calcCarNativeCCHRoute(freeReq).exists(_.itineraries.nonEmpty) shouldBe false
      workerRef.stop()

      // End-to-end with staticGH router: TollChoice.Free bypasses GH and uses R5 toll-free detour
      ghRouter ! freeReq
      val ghFallbackResponse = expectMsgType[RoutingResponse](30 seconds)
      val carOption = ghFallbackResponse.itineraries.find(_.tripClassifier == CAR).get
      carOption.costEstimate should be <= 2.0
      carOption.totalTravelTimeInSecs shouldBe 284
    }
  }

  "R5Wrapper withTransit = true (generateSkimsForAllModes)" should {
    "apply TollChoice.Free to personal car without inflating ride-hail fare costs" in {
      val personalReq = RoutingRequest(
        origin,
        destination,
        time,
        withTransit = true,
        streetVehicles = Vector(carVehicle("personal-car-1"), bodyVehicle),
        attributesOfIndividual = Some(personAttributes(vot = TollChoice.FastestVot)),
        tollChoice = Some(TollChoice.Free),
        triggerId = 0
      )
      router ! personalReq
      val personalResp = expectMsgType[RoutingResponse](30 seconds)
      val personalCarOpt = personalResp.itineraries.find(_.tripClassifier == CAR)
      personalCarOpt shouldBe defined
      personalCarOpt.get.costEstimate should be <= 2.0
      personalCarOpt.get.totalTravelTimeInSecs shouldBe 284

      val rhVehicle = carVehicle("rideHailVehicle-1@GlobalRHM")
      val rhReq = personalReq.copy(
        streetVehicles = Vector(rhVehicle, bodyVehicle),
        triggerId = 1
      )
      router ! rhReq
      val rhResp = expectMsgType[RoutingResponse](30 seconds)
      val rideHailOpt = rhResp.itineraries
        .find(t => t.legs.exists(_.beamVehicleId.toString.startsWith("rideHailVehicle")))
      rideHailOpt shouldBe defined
      rideHailOpt.get.totalTravelTimeInSecs should be < 284
    }

    "apply TollChoice.Free to CAR_HOV2 withTransit = true and take the toll-free route" in {
      val hov2Vehicle = carVehicle("personal-hov2-1").copy(mode = CAR_HOV2)
      val hov2Req = RoutingRequest(
        origin,
        destination,
        time,
        withTransit = true,
        streetVehicles = Vector(hov2Vehicle, bodyVehicle),
        attributesOfIndividual = Some(personAttributes(vot = TollChoice.FastestVot)),
        tollChoice = Some(TollChoice.Free),
        triggerId = 2
      )
      router ! hov2Req
      val hov2Resp = expectMsgType[RoutingResponse](30 seconds)
      val hov2Opt = hov2Resp.itineraries.find(_.tripClassifier == CAR_HOV2)
      hov2Opt shouldBe defined
      hov2Opt.get.costEstimate should be <= 2.0
      hov2Opt.get.totalTravelTimeInSecs shouldBe 284
    }
  }

  "Corridor integration: ActivitySim toll choice routing & skim attribution" should {
    "route low-VOT DRIVEALONEPAY onto tolled link and record SOVTOLL/VTOLL" in {
      val req = RoutingRequest(
        origin,
        destination,
        time,
        withTransit = false,
        streetVehicles = Vector(carVehicle()),
        attributesOfIndividual = Some(personAttributes(vot = TollChoice.AvoidTollVot)),
        tollChoice = Some(TollChoice.Toll),
        triggerId = 0
      )
      router ! req
      val response = expectMsgType[RoutingResponse](30 seconds)
      val carTrip = response.itineraries.find(_.tripClassifier == CAR).get
      carTrip.totalTravelTimeInSecs shouldBe 142
      carTrip.costEstimate shouldBe 3.0

      val plannedLeg = PopulationUtils.createLeg("car")
      TollChoice.writeToLeg(plannedLeg, TollChoice.Toll)
      val (pathType, btoll, vtoll) = PersonAgent.resolveActivitySimTollAttribution(
        enforceActivitySimTollChoice = true,
        plannedLeg = Some(plannedLeg),
        tripClassifier = carTrip.tripClassifier,
        tollInDollars = carTrip.costEstimate
      )
      pathType shouldBe Some(ActivitySimPathType.SOVTOLL)
      vtoll shouldBe 300.0
      btoll shouldBe 0.0
    }

    "route high-VOT DRIVEALONEFREE onto toll-free detour and record SOV/BTOLL" in {
      val req = RoutingRequest(
        origin,
        destination,
        time,
        withTransit = false,
        streetVehicles = Vector(carVehicle()),
        attributesOfIndividual = Some(personAttributes(vot = TollChoice.FastestVot)),
        tollChoice = Some(TollChoice.Free),
        triggerId = 0
      )
      router ! req
      val response = expectMsgType[RoutingResponse](30 seconds)
      val carTrip = response.itineraries.find(_.tripClassifier == CAR).get
      carTrip.totalTravelTimeInSecs shouldBe 284
      carTrip.costEstimate should be <= 2.0

      val plannedLeg = PopulationUtils.createLeg("car")
      TollChoice.writeToLeg(plannedLeg, TollChoice.Free)
      val (pathType, btoll, vtoll) = PersonAgent.resolveActivitySimTollAttribution(
        enforceActivitySimTollChoice = true,
        plannedLeg = Some(plannedLeg),
        tripClassifier = carTrip.tripClassifier,
        tollInDollars = carTrip.costEstimate
      )
      pathType shouldBe Some(ActivitySimPathType.SOV)
      vtoll shouldBe 0.0
      btoll shouldBe (carTrip.costEstimate * 100.0)
    }

    "revert to agent VOT-driven routing and legacy SOV/BTOLL when enforceActivitySimTollChoice = false" in {
      val lowVotLegacyReq = RoutingRequest(
        origin,
        destination,
        time,
        withTransit = false,
        streetVehicles = Vector(carVehicle()),
        attributesOfIndividual = Some(personAttributes(vot = TollChoice.AvoidTollVot)),
        tollChoice = None,
        triggerId = 0
      )
      router ! lowVotLegacyReq
      val lowVotTrip = expectMsgType[RoutingResponse](30 seconds).itineraries.find(_.tripClassifier == CAR).get
      lowVotTrip.totalTravelTimeInSecs shouldBe 284

      val highVotLegacyReq = lowVotLegacyReq.copy(
        attributesOfIndividual = Some(personAttributes(vot = TollChoice.FastestVot))
      )
      router ! highVotLegacyReq
      val highVotTrip = expectMsgType[RoutingResponse](30 seconds).itineraries.find(_.tripClassifier == CAR).get
      highVotTrip.totalTravelTimeInSecs shouldBe 142
      highVotTrip.costEstimate shouldBe 3.0

      val plannedLeg = PopulationUtils.createLeg("car")
      TollChoice.writeToLeg(plannedLeg, TollChoice.Toll)
      val (pathType, btoll, vtoll) = PersonAgent.resolveActivitySimTollAttribution(
        enforceActivitySimTollChoice = false,
        plannedLeg = Some(plannedLeg),
        tripClassifier = highVotTrip.tripClassifier,
        tollInDollars = highVotTrip.costEstimate
      )
      pathType shouldBe None
      btoll shouldBe 300.0
      vtoll shouldBe 0.0
    }
  }

  override def afterAll(): Unit = {
    shutdown()
  }
}
