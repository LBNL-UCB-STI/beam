package beam.scoring

import beam.agentsim.agents.choice.mode.{ModeChoiceMultinomialLogit, ModeIncentive}
import beam.agentsim.agents.modalbehaviors.ChoosesMode
import beam.agentsim.agents.vehicles.{BeamVehicle, BeamVehicleType, VehicleManager}
import beam.agentsim.events.{LeavingParkingEvent, ModeChoiceEvent}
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
import beam.sim.population.{AttributesOfIndividual, HouseholdAttributes}
import beam.sim.population.PopulationAdjustment.BEAM_ATTRIBUTES
import beam.sim.{BeamConfigChangesObservable, BeamScenario, BeamServices}
import beam.utils.TestConfigUtils.testConfig
import com.typesafe.config.ConfigValueFactory
import org.matsim.api.core.v01.population.{Person, Plan}
import org.matsim.api.core.v01.{Coord, Id, IdMap}
import org.matsim.core.api.experimental.events.EventsManager
import org.matsim.core.events.EventsUtils
import org.matsim.core.population.PopulationUtils
import org.matsim.core.scoring.ExperiencedPlansService
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.{mock, when}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class BeamScoringFunctionFactorySpec extends AnyWordSpec with Matchers {

  private def buildFixture(subtractExpectedScores: Boolean): (
    BeamScoringFunctionFactory,
    ModeChoiceMultinomialLogit,
    Person,
    AttributesOfIndividual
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

    val attributes = AttributesOfIndividual(
      householdAttributes = HouseholdAttributes.EMPTY,
      modalityStyle = None,
      isMale = false,
      availableModes = Seq(BeamMode.CAR, BeamMode.WALK),
      rideHailServiceSubscription = Seq.empty,
      valueOfTime = 20.0,
      age = None,
      income = None
    )

    val person = PopulationUtils.getFactory.createPerson(Id.createPersonId("p1"))
    person.getCustomAttributes.put(BEAM_ATTRIBUTES, attributes)
    val plan = PopulationUtils.getFactory.createPlan()
    val homeAct = PopulationUtils.getFactory.createActivityFromCoord("Home", new Coord(0, 0))
    val leg = PopulationUtils.getFactory.createLeg("car")
    val workAct = PopulationUtils.getFactory.createActivityFromCoord("Work", new Coord(10, 0))
    plan.addActivity(homeAct)
    plan.addLeg(leg)
    plan.addActivity(workAct)
    person.addPlan(plan)
    person.setSelectedPlan(plan)

    (factory, logit, person, attributes)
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
    val driveLeg2Raw = EmbodiedBeamLeg(
      beamLeg = BeamLeg(29400, BeamMode.CAR, 60, BeamPath.empty),
      beamVehicleId = carVehicleId,
      beamVehicleTypeId = carTypeId,
      asDriver = true,
      cost = 0.0,
      unbecomeDriverOnCompletion = true
    )
    val driveLeg2 =
      if (quotedParkingCost != 0.0) ChoosesMode.withQuotedParkingCost(driveLeg2Raw, quotedParkingCost)
      else driveLeg2Raw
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
      val (factoryZero, _, personZero, _) = buildFixture(subtractExpectedScores = true)
      val legZero =
        personZero.getSelectedPlan.getPlanElements.get(1).asInstanceOf[org.matsim.api.core.v01.population.Leg]
      legZero.getAttributes.putAttribute("trip_dur_min", 12.0)
      legZero.getAttributes.putAttribute("trip_cost_dollars", 0.0)
      val scorerZero = factoryZero.createNewScoringFunction(personZero)
      scorerZero.handleEvent(makeModeChoiceEvent(personZero, makeAutoTripWithParkingQuote(0.0, 0.0)))
      scorerZero.finish()

      val (factoryPaid, logitPaid, personPaid, attrsPaid) = buildFixture(subtractExpectedScores = true)
      val legPaid =
        personPaid.getSelectedPlan.getPlanElements.get(1).asInstanceOf[org.matsim.api.core.v01.population.Leg]
      legPaid.getAttributes.putAttribute("trip_dur_min", 12.0)
      legPaid.getAttributes.putAttribute("trip_cost_dollars", 0.0)
      val paidTrip = makeAutoTripWithParkingQuote(0.0, 10.0)

      // Within-day mode choice must still observe the quoted $10 parking fee
      val zeroTripUtility = logitPaid.utilityOf(makeAutoTripWithParkingQuote(0.0, 0.0), attrsPaid, None, None)
      val paidTripUtility = logitPaid.utilityOf(paidTrip, attrsPaid, None, None)
      (zeroTripUtility - paidTripUtility) shouldBe 10.0 +- 1e-6

      val scorerPaid = factoryPaid.createNewScoringFunction(personPaid)
      scorerPaid.handleEvent(makeModeChoiceEvent(personPaid, paidTrip))
      scorerPaid.handleEvent(
        makeLeavingParkingEvent(personPaid, parkingCostInDollars = 10.0, energyChargeInDollars = 0.0)
      )
      scorerPaid.finish()

      (scorerZero.getScore - scorerPaid.getScore) shouldBe 10.0 +- 1e-6
    }

    "count a $10 parking fee exactly once when subtractExpectedScores is true without trip_cost_dollars" in {
      val (factoryZero, _, personZero, _) = buildFixture(subtractExpectedScores = true)
      val scorerZero = factoryZero.createNewScoringFunction(personZero)
      scorerZero.handleEvent(makeModeChoiceEvent(personZero, makeAutoTripWithParkingQuote(0.0, 0.0)))
      scorerZero.finish()

      val (factoryPaid, _, personPaid, _) = buildFixture(subtractExpectedScores = true)
      val scorerPaid = factoryPaid.createNewScoringFunction(personPaid)
      scorerPaid.handleEvent(makeModeChoiceEvent(personPaid, makeAutoTripWithParkingQuote(0.0, 10.0)))
      scorerPaid.handleEvent(
        makeLeavingParkingEvent(personPaid, parkingCostInDollars = 10.0, energyChargeInDollars = 0.0)
      )
      scorerPaid.finish()

      (scorerZero.getScore - scorerPaid.getScore) shouldBe 10.0 +- 1e-6
    }

    "count a $10 parking fee, toll, and EV energyCharge each exactly once when subtractExpectedScores is false" in {
      val (factoryBase, _, personBase, _) = buildFixture(subtractExpectedScores = false)
      val scorerBase = factoryBase.createNewScoringFunction(personBase)
      scorerBase.handleEvent(makeModeChoiceEvent(personBase, makeAutoTripWithParkingQuote(0.0, 0.0)))
      scorerBase.finish()

      val (factoryWithCharges, _, personWithCharges, _) = buildFixture(subtractExpectedScores = false)
      val scorerWithCharges = factoryWithCharges.createNewScoringFunction(personWithCharges)
      val tripWithTollAndParking = makeAutoTripWithParkingQuote(tollOrFuelCost = 3.5, quotedParkingCost = 10.0)
      scorerWithCharges.handleEvent(makeModeChoiceEvent(personWithCharges, tripWithTollAndParking))
      scorerWithCharges.handleEvent(
        makeLeavingParkingEvent(personWithCharges, parkingCostInDollars = 10.0, energyChargeInDollars = 2.25)
      )
      scorerWithCharges.finish()

      (scorerBase.getScore - scorerWithCharges.getScore) shouldBe (3.5 + 10.0 + 2.25) +- 1e-6
    }
  }
}
