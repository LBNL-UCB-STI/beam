package beam.scoring

import beam.agentsim.agents.choice.mode.{ModeChoiceMultinomialLogit, ModeIncentive}
import beam.agentsim.agents.vehicles.{BeamVehicleType, VehicleManager}
import beam.agentsim.events.{LeavingParkingEvent, ModeChoiceEvent, ReplanningEvent, SpaceTime}
import beam.agentsim.infrastructure.ParkingInquiry.ParkingActivityType
import beam.agentsim.infrastructure.ParkingStall
import beam.agentsim.infrastructure.parking.{ParkingType, PricingModel}
import beam.agentsim.infrastructure.taz.TAZ
import beam.router.Modes.BeamMode
import beam.router.model.{BeamLeg, BeamPath, EmbodiedBeamLeg, EmbodiedBeamTrip}
import beam.router.r5.{BikeLanesAdjustment, BikeLanesData}
import beam.router.skim.readonly.TransitCrowdingSkims
import beam.sim.common.GeoUtilsImpl
import beam.sim.config.{BeamConfig, BeamConfigHolder}
import beam.sim.population.PopulationAdjustment.BEAM_ATTRIBUTES
import beam.sim.population.{AttributesOfIndividual, HouseholdAttributes}
import beam.sim.{BeamConfigChangesObservable, BeamScenario, BeamServices}
import beam.utils.TestConfigUtils.testConfig
import com.conveyal.r5.streets.{EdgeStore, StreetLayer}
import com.conveyal.r5.transit.TransportNetwork
import com.typesafe.config.ConfigValueFactory
import org.locationtech.jts.geom.{Coordinate, GeometryFactory}
import org.matsim.api.core.v01.population.{Person, Plan}
import org.matsim.api.core.v01.{Coord, Id, IdMap}
import org.matsim.core.api.experimental.events.EventsManager
import org.matsim.core.events.EventsUtils
import org.matsim.core.population.PopulationUtils
import org.matsim.core.scoring.ExperiencedPlansService
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.{mock, when}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class BeamScoringFunctionFactorySpec extends AnyWordSpec with Matchers {

  private val defaultAttributes = AttributesOfIndividual(
    householdAttributes = HouseholdAttributes.EMPTY,
    modalityStyle = None,
    isMale = false,
    availableModes = Seq(BeamMode.CAR, BeamMode.WALK, BeamMode.DRIVE_TRANSIT, BeamMode.TRANSIT),
    rideHailServiceSubscription = Seq.empty,
    valueOfTime = 20.0,
    age = None,
    income = None
  )

  private def buildFixture(subtractExpectedScores: Boolean): (
    BeamScoringFunctionFactory,
    ModeChoiceMultinomialLogit,
    BeamServices
  ) = {
    val config = testConfig("test/input/beamville/beam.conf")
      .withValue("beam.agentsim.agents.modalBehaviors.multinomialLogit.units", ConfigValueFactory.fromAnyRef("dollars"))
      .withValue("beam.replanning.subtractExpectedScores", ConfigValueFactory.fromAnyRef(subtractExpectedScores))
      .withValue(
        "beam.agentsim.agents.tripBehaviors.multinomialLogit.score_activities",
        ConfigValueFactory.fromAnyRef(false)
      )
      .withValue(
        "beam.agentsim.agents.modalBehaviors.multinomialLogit.params.car_intercept",
        ConfigValueFactory.fromAnyRef(0.0)
      )
      .withValue(
        "beam.agentsim.agents.modalBehaviors.multinomialLogit.params.walk_intercept",
        ConfigValueFactory.fromAnyRef(0.0)
      )
      .withValue("beam.debug.agentTripScoresInterval", ConfigValueFactory.fromAnyRef(0))
      .withValue("beam.outputs.generalizedLinkStatsInterval", ConfigValueFactory.fromAnyRef(0))
      .resolve()

    val beamConfig = BeamConfig(config)
    val observable = mock(classOf[BeamConfigChangesObservable])
    val beamConfigHolder = new BeamConfigHolder(observable, beamConfig)
    val (model, modeModel) = ModeChoiceMultinomialLogit.buildModelFromConfig(beamConfigHolder)

    val beamServices = mock(classOf[BeamServices])
    val beamScenario = mock(classOf[BeamScenario])
    when(beamServices.beamConfig).thenReturn(beamConfig)
    when(beamServices.beamScenario).thenReturn(beamScenario)
    when(beamServices.geo).thenReturn(new GeoUtilsImpl(beamConfig))
    when(beamScenario.modeIncentives).thenReturn(ModeIncentive(Map.empty[BeamMode, List[ModeIncentive.Incentive]]))
    when(beamServices.bikeLanesAdjustment).thenReturn(new BikeLanesAdjustment(new BikeLanesData(1.0, Set.empty)))

    val transitCrowding = mock(classOf[TransitCrowdingSkims])
    when(transitCrowding.getTransitOccupancyLevelForPercentile(any(), any())).thenReturn(0.0)
    val eventsManager: EventsManager = EventsUtils.createEventsManager()

    val logit = new ModeChoiceMultinomialLogit(
      beamServices = beamServices,
      model = model,
      modeModel = modeModel,
      transitVehicleTypeVOTMultipliers = Map.empty,
      beamConfigHolder = beamConfigHolder,
      transitCrowding = transitCrowding,
      eventsManager = eventsManager
    )

    when(beamServices.modeChoiceCalculatorFactory).thenReturn((_: AttributesOfIndividual) => logit)

    val experiencedPlansService = mock(classOf[ExperiencedPlansService])
    when(experiencedPlansService.getExperiencedPlans).thenReturn(new IdMap[Person, Plan](classOf[Person]))

    val factory = new BeamScoringFunctionFactory(beamServices, observable, experiencedPlansService)

    (factory, logit, beamServices)
  }

  private def makePerson(attributes: AttributesOfIndividual, expectedCost: Option[Double]): Person = {
    val person = PopulationUtils.getFactory.createPerson(Id.createPersonId("p1"))
    person.getCustomAttributes.put(BEAM_ATTRIBUTES, attributes)
    val plan = PopulationUtils.getFactory.createPlan()
    val homeAct = PopulationUtils.getFactory.createActivityFromCoord("Home", new Coord(0, 0))
    val leg = PopulationUtils.getFactory.createLeg("car")
    expectedCost.foreach { cost =>
      leg.getAttributes.putAttribute("trip_dur_min", 12.0)
      leg.getAttributes.putAttribute("trip_cost_dollars", cost)
    }
    val workAct = PopulationUtils.getFactory.createActivityFromCoord("Work", new Coord(10, 0))
    plan.addActivity(homeAct)
    plan.addLeg(leg)
    plan.addActivity(workAct)
    person.addPlan(plan)
    person.setSelectedPlan(plan)
    person
  }

  private def scoreTrip(
    factory: BeamScoringFunctionFactory,
    person: Person,
    trip: EmbodiedBeamTrip,
    leavingParking: Option[LeavingParkingEvent] = None
  ): Double = {
    val scorer = factory.createNewScoringFunction(person)
    scorer.handleEvent(makeModeChoiceEvent(person, trip))
    leavingParking.foreach(scorer.handleEvent)
    scorer.finish()
    scorer.getScore
  }

  private def makeAutoTripWithParkingQuote(tollOrFuelCost: Double, quotedParkingCost: Double): EmbodiedBeamTrip = {
    val bodyVehicleId = Id.createVehicleId("body-p1")
    val bodyTypeId = Id.create("BODY-TYPE-DEFAULT", classOf[BeamVehicleType])
    val carVehicleId = Id.createVehicleId("car-1")
    val carTypeId = Id.create("beamVilleCar", classOf[BeamVehicleType])

    val accessWalk = EmbodiedBeamLeg.dummyLegAt(
      start = 28800,
      vehicleId = bodyVehicleId,
      isLastLeg = false,
      location = new Coord(0, 0),
      mode = BeamMode.WALK,
      vehicleTypeId = bodyTypeId,
      duration = 60
    )
    val driveLeg1 = EmbodiedBeamLeg(
      beamLeg = BeamLeg(28860, BeamMode.CAR, 540, BeamPath.empty),
      beamVehicleId = carVehicleId,
      beamVehicleTypeId = carTypeId,
      asDriver = true,
      cost = tollOrFuelCost,
      unbecomeDriverOnCompletion = false
    )
    val driveLeg2 = EmbodiedBeamLeg(
      beamLeg = BeamLeg(29400, BeamMode.CAR, 60, BeamPath.empty),
      beamVehicleId = carVehicleId,
      beamVehicleTypeId = carTypeId,
      asDriver = true,
      cost = quotedParkingCost,
      unbecomeDriverOnCompletion = true,
      quotedParkingCost = quotedParkingCost
    )
    val egressWalk = EmbodiedBeamLeg.dummyLegAt(
      start = 29460,
      vehicleId = bodyVehicleId,
      isLastLeg = true,
      location = new Coord(-122.4, 37.8),
      mode = BeamMode.WALK,
      vehicleTypeId = bodyTypeId,
      duration = 60
    )
    EmbodiedBeamTrip(Vector(accessWalk, driveLeg1, driveLeg2, egressWalk))
  }

  private def makeDriveTransitTripWithParkingQuote(
    tollOrFuelCost: Double,
    quotedParkingCost: Double
  ): EmbodiedBeamTrip = {
    val bodyVehicleId = Id.createVehicleId("body-p1")
    val bodyTypeId = Id.create("BODY-TYPE-DEFAULT", classOf[BeamVehicleType])
    val carVehicleId = Id.createVehicleId("car-1")
    val carTypeId = Id.create("beamVilleCar", classOf[BeamVehicleType])
    val busVehicleId = Id.createVehicleId("bus-1")
    val busTypeId = Id.create("BUS-DEFAULT", classOf[BeamVehicleType])

    val accessWalk = EmbodiedBeamLeg.dummyLegAt(
      start = 28800,
      vehicleId = bodyVehicleId,
      isLastLeg = false,
      location = new Coord(0, 0),
      mode = BeamMode.WALK,
      vehicleTypeId = bodyTypeId,
      duration = 60
    )
    val driveLeg1 = EmbodiedBeamLeg(
      beamLeg = BeamLeg(28860, BeamMode.CAR, 300, BeamPath.empty),
      beamVehicleId = carVehicleId,
      beamVehicleTypeId = carTypeId,
      asDriver = true,
      cost = tollOrFuelCost,
      unbecomeDriverOnCompletion = false
    )
    val driveLeg2 = EmbodiedBeamLeg(
      beamLeg = BeamLeg(29160, BeamMode.CAR, 60, BeamPath.empty),
      beamVehicleId = carVehicleId,
      beamVehicleTypeId = carTypeId,
      asDriver = true,
      cost = quotedParkingCost,
      unbecomeDriverOnCompletion = true,
      quotedParkingCost = quotedParkingCost
    )
    val walkToTransit = EmbodiedBeamLeg.dummyLegAt(
      start = 29220,
      vehicleId = bodyVehicleId,
      isLastLeg = false,
      location = new Coord(-122.4, 37.8),
      mode = BeamMode.WALK,
      vehicleTypeId = bodyTypeId,
      duration = 60
    )
    val transitLeg = EmbodiedBeamLeg(
      beamLeg = BeamLeg(29280, BeamMode.BUS, 300, BeamPath.empty),
      beamVehicleId = busVehicleId,
      beamVehicleTypeId = busTypeId,
      asDriver = false,
      cost = 2.0,
      unbecomeDriverOnCompletion = false
    )
    val egressWalk = EmbodiedBeamLeg.dummyLegAt(
      start = 29580,
      vehicleId = bodyVehicleId,
      isLastLeg = true,
      location = new Coord(-122.39, 37.81),
      mode = BeamMode.WALK,
      vehicleTypeId = bodyTypeId,
      duration = 60
    )
    EmbodiedBeamTrip(Vector(accessWalk, driveLeg1, driveLeg2, walkToTransit, transitLeg, egressWalk))
  }

  private def makeModeChoiceEvent(person: Person, trip: EmbodiedBeamTrip): ModeChoiceEvent = {
    new ModeChoiceEvent(
      28800.0,
      person.getId,
      trip.tripClassifier.value,
      "CAR_BASED",
      0.0,
      "1",
      "car",
      true,
      1000.0,
      0,
      trip,
      "Home",
      "Work",
      "trip-1"
    )
  }

  private def makeLeavingParkingEvent(
    person: Person,
    parkingCostInDollars: Double,
    energyChargeInDollars: Double
  ): LeavingParkingEvent = {
    val stall = ParkingStall(
      Id.create("1", classOf[TAZ]),
      Id.create("zone-1", classOf[beam.agentsim.infrastructure.parking.ParkingZoneId]),
      new Coord(1000, 0),
      parkingCostInDollars,
      None,
      Some(PricingModel.FlatFee(parkingCostInDollars)),
      ParkingType.Public,
      ParkingActivityType.Working,
      VehicleManager.AnyManager
    )
    LeavingParkingEvent(
      time = 29460.0,
      stall = stall,
      score = -parkingCostInDollars - energyChargeInDollars,
      driverId = person.getId.toString,
      vehId = Id.createVehicleId("car-1"),
      emissionsProfile = None
    )
  }

  "BeamScoringFunctionFactory" should {
    "count a $10 parking fee exactly once when subtractExpectedScores is true with expectedCost = 0" in {
      val (factoryZero, _, _) = buildFixture(subtractExpectedScores = true)
      val personZero = makePerson(defaultAttributes, expectedCost = Some(0.0))
      val scoreZero = scoreTrip(factoryZero, personZero, makeAutoTripWithParkingQuote(0.0, 0.0))

      val (factoryPaid, logitPaid, _) = buildFixture(subtractExpectedScores = true)
      val personPaid = makePerson(defaultAttributes, expectedCost = Some(0.0))
      val paidTrip = makeAutoTripWithParkingQuote(0.0, 10.0)

      // Within-day mode choice must still observe the quoted $10 parking fee
      val zeroTripUtility = logitPaid.utilityOf(makeAutoTripWithParkingQuote(0.0, 0.0), defaultAttributes, None, None)
      val paidTripUtility = logitPaid.utilityOf(paidTrip, defaultAttributes, None, None)
      (zeroTripUtility - paidTripUtility) shouldBe 10.0 +- 1e-6

      val scorePaid = scoreTrip(
        factoryPaid,
        personPaid,
        paidTrip,
        Some(makeLeavingParkingEvent(personPaid, parkingCostInDollars = 10.0, energyChargeInDollars = 0.0))
      )

      (scoreZero - scorePaid) shouldBe 10.0 +- 1e-6
    }

    "count a $10 parking fee exactly once when subtractExpectedScores is true without trip_cost_dollars" in {
      val (factoryZero, _, _) = buildFixture(subtractExpectedScores = true)
      val personZero = makePerson(defaultAttributes, expectedCost = None)
      val scoreZero = scoreTrip(factoryZero, personZero, makeAutoTripWithParkingQuote(0.0, 0.0))

      val (factoryPaid, _, _) = buildFixture(subtractExpectedScores = true)
      val personPaid = makePerson(defaultAttributes, expectedCost = None)
      val scorePaid = scoreTrip(
        factoryPaid,
        personPaid,
        makeAutoTripWithParkingQuote(0.0, 10.0),
        Some(makeLeavingParkingEvent(personPaid, parkingCostInDollars = 10.0, energyChargeInDollars = 0.0))
      )

      (scoreZero - scorePaid) shouldBe 10.0 +- 1e-6
    }

    "count a $10 parking fee, toll, and EV energyCharge each exactly once when subtractExpectedScores is false" in {
      val (factoryBase, _, _) = buildFixture(subtractExpectedScores = false)
      val personBase = makePerson(defaultAttributes, expectedCost = None)
      val scoreBase = scoreTrip(factoryBase, personBase, makeAutoTripWithParkingQuote(0.0, 0.0))

      val (factoryWithCharges, _, _) = buildFixture(subtractExpectedScores = false)
      val personWithCharges = makePerson(defaultAttributes, expectedCost = None)
      val scoreWithCharges = scoreTrip(
        factoryWithCharges,
        personWithCharges,
        makeAutoTripWithParkingQuote(tollOrFuelCost = 3.5, quotedParkingCost = 10.0),
        Some(makeLeavingParkingEvent(personWithCharges, parkingCostInDollars = 10.0, energyChargeInDollars = 2.25))
      )

      (scoreBase - scoreWithCharges) shouldBe (3.5 + 10.0 + 2.25) +- 1e-6
    }

    "roll back a replanned trip's quoted costs on ReplanningEvent before scoring the replacement trip" in {
      val (factoryBase, _, beamServices) = buildFixture(subtractExpectedScores = false)
      val personBase = makePerson(defaultAttributes, expectedCost = None)
      val scoreBase = scoreTrip(factoryBase, personBase, makeAutoTripWithParkingQuote(0.0, 0.0))

      val (factoryReplanned, _, _) = buildFixture(subtractExpectedScores = false)
      val personReplanned = makePerson(defaultAttributes, expectedCost = None)
      val scorer = factoryReplanned.createNewScoringFunction(personReplanned)
      scorer.handleEvent(
        makeModeChoiceEvent(
          personReplanned,
          makeAutoTripWithParkingQuote(tollOrFuelCost = 5.0, quotedParkingCost = 10.0)
        )
      )
      scorer.handleEvent(new ReplanningEvent(29000.0, personReplanned.getId, "ParkingNotAvailable"))
      scorer.handleEvent(
        makeModeChoiceEvent(
          personReplanned,
          makeAutoTripWithParkingQuote(tollOrFuelCost = 0.0, quotedParkingCost = 10.0)
        )
      )
      scorer.handleEvent(
        makeLeavingParkingEvent(personReplanned, parkingCostInDollars = 10.0, energyChargeInDollars = 0.0)
      )
      scorer.finish()

      val replanningPenalty = beamServices.beamConfig.beam.replanning.replanningPenaltyInDollars
      (scoreBase - scorer.getScore) shouldBe (10.0 + replanningPenalty) +- 1e-6
    }

    "count a $10 parking fee once for DRIVE_TRANSIT while keeping it visible to mode choice" in {
      val (factoryZero, _, _) = buildFixture(subtractExpectedScores = true)
      val personZero = makePerson(defaultAttributes, expectedCost = Some(0.0))
      val zeroTrip = makeDriveTransitTripWithParkingQuote(0.0, 0.0)
      zeroTrip.tripClassifier shouldBe BeamMode.DRIVE_TRANSIT
      val scoreZero = scoreTrip(factoryZero, personZero, zeroTrip)

      val (factoryPaid, logitPaid, _) = buildFixture(subtractExpectedScores = true)
      val personPaid = makePerson(defaultAttributes, expectedCost = Some(0.0))
      val paidTrip = makeDriveTransitTripWithParkingQuote(0.0, 10.0)
      paidTrip.tripClassifier shouldBe BeamMode.DRIVE_TRANSIT

      val zeroTripUtility = logitPaid.utilityOf(zeroTrip, defaultAttributes, None, None)
      val paidTripUtility = logitPaid.utilityOf(paidTrip, defaultAttributes, None, None)
      (zeroTripUtility - paidTripUtility) shouldBe 10.0 +- 1e-6

      val scorePaid = scoreTrip(
        factoryPaid,
        personPaid,
        paidTrip,
        Some(makeLeavingParkingEvent(personPaid, parkingCostInDollars = 10.0, energyChargeInDollars = 0.0))
      )

      (scoreZero - scorePaid) shouldBe 10.0 +- 1e-6
    }

    "strip quoted parking cost cleanly after EmbodiedBeamLeg.splitLegForParking" in {
      val (_, _, beamServices) = buildFixture(subtractExpectedScores = false)
      val transportNetwork = new TransportNetwork()
      val streetLayer = mock(classOf[StreetLayer])
      val edgeStore = mock(classOf[EdgeStore])
      val edge = mock(classOf[EdgeStore#Edge])
      val lineString = new GeometryFactory().createLineString(
        Array(new Coordinate(-122.4, 37.8), new Coordinate(-122.39, 37.81))
      )
      transportNetwork.streetLayer = streetLayer
      streetLayer.edgeStore = edgeStore
      when(edgeStore.getCursor(anyInt())).thenReturn(edge)
      when(edge.getLengthM).thenReturn(100.0)
      when(edge.getGeometry).thenReturn(lineString)

      val path = BeamPath(
        linkIds = Array(1, 2, 3, 4, 5),
        linkTravelTime = Array(0.0, 10.0, 20.0, 30.0, 40.0),
        transitStops = None,
        startPoint = SpaceTime(new Coord(-122.4, 37.8), 28860),
        endPoint = SpaceTime(new Coord(-122.39, 37.81), 28960),
        distanceInM = 400.0
      )
      val leg = EmbodiedBeamLeg(
        beamLeg = BeamLeg(28860, BeamMode.CAR, 100, path),
        beamVehicleId = Id.createVehicleId("car-1"),
        beamVehicleTypeId = Id.create("beamVilleCar", classOf[BeamVehicleType]),
        asDriver = true,
        cost = 13.5,
        unbecomeDriverOnCompletion = true,
        quotedParkingCost = 10.0
      )

      val splitLegs = EmbodiedBeamLeg.splitLegForParking(leg, beamServices, transportNetwork)
      splitLegs should have size 2
      splitLegs.head.quotedParkingCost shouldBe 10.0
      splitLegs(1).quotedParkingCost shouldBe 0.0

      val strippedTrip = EmbodiedBeamTrip(splitLegs).withoutQuotedParkingCost
      strippedTrip.costEstimate shouldBe 3.5 +- 1e-6
      strippedTrip.legs.map(_.quotedParkingCost) shouldBe Vector(0.0, 0.0)
    }
  }
}
