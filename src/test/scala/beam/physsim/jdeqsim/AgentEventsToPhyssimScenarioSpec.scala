package beam.physsim.jdeqsim

import beam.router.TollChoice
import beam.sim.config.BeamConfig
import beam.sim.{BeamConfigChangesObservable, BeamHelper}
import beam.utils.EventReader.fromXmlFile
import beam.utils.TestConfigUtils.testConfig
import com.typesafe.config.{Config, ConfigValueFactory}
import org.matsim.api.core.v01.Id
import org.matsim.api.core.v01.events.Event
import org.matsim.api.core.v01.network.Link
import org.matsim.api.core.v01.population.{Activity, Leg, Person, PlanElement, Population}
import org.matsim.core.events.EventsManagerImpl
import org.matsim.core.population.routes.NetworkRoute
import org.matsim.core.population.routes.RouteUtils
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

import scala.jdk.CollectionConverters._

class AgentEventsToPhyssimScenarioSpec extends AnyWordSpecLike with Matchers {
  val configPath = "test/input/beamville/beam-freight.conf"
  val beamTypesafeConfig: Config = testConfig(configPath).resolve()

  val beamHelper: BeamHelper = new BeamHelper {}
  val (execCfg, matsimScenario, beamScenario, beamSvc, _) = beamHelper.prepareBeamService(beamTypesafeConfig, None)

  val events: IndexedSeq[Event] = fromXmlFile(
    "test/test-resources/beam/agentsim/produced_events/freight-double-parking.xml.gz"
  )
  val eventsManager = new EventsManagerImpl

  val agentSimToPhysSimPlanConverter = new AgentSimToPhysSimPlanConverter(
    eventsManager,
    beamScenario.transportNetwork,
    beamSvc.matsimServices.getControlerIO,
    matsimScenario,
    beamSvc,
    new BeamConfigChangesObservable(execCfg.beamConfig, Some(configPath)),
    None
  )
  events.foreach(event => agentSimToPhysSimPlanConverter.handleEvent(event))
  val population: Population = agentSimToPhysSimPlanConverter.generatePopulation()

  "AgentSimToPhysSimPlanConverter" must {
    "generate correct physsim plans for Public Transport" in {
      val persons = population.getPersons.asScala
      persons.size shouldBe 1170
      val bus = persons(Id.createPersonId("bus:B1-EAST-1-0"))
      val busPlan = bus.getSelectedPlan.getPlanElements.asScala.toList
      busPlan.length shouldBe 9
      val initialAct :: leg1 :: stop1 :: leg2 :: stop2 :: leg3 :: stop3 :: leg4 :: finalDestination :: Nil = busPlan
      initialAct.asInstanceOf[Activity].getStartTime shouldBe 'undefined
      initialAct.asInstanceOf[Activity].getEndTime.seconds() shouldBe 21720.0
      leg1.asInstanceOf[Leg].getMode shouldBe "car"
      leg1.asInstanceOf[Leg].getDepartureTime.seconds() shouldBe 21720.0
      leg1.getAttributes.getAttribute("travel_time") shouldBe 90.0
      getLegLinks(leg1) should contain theSameElementsInOrderAs List(233, 252, 250, 244)
      stop1.asInstanceOf[Activity].getType shouldBe "DummyActivity"
      stop1.asInstanceOf[Activity].getEndTime.seconds() shouldBe 21930
      leg2.asInstanceOf[Leg].getDepartureTime.seconds() shouldBe 21930
      stop2.asInstanceOf[Activity].getEndTime.seconds() shouldBe 22140
      leg3.asInstanceOf[Leg].getDepartureTime.seconds() shouldBe 22140
      stop3.asInstanceOf[Activity].getEndTime.seconds() shouldBe 22350
      leg4.asInstanceOf[Leg].getDepartureTime.seconds() shouldBe 22350
      finalDestination.asInstanceOf[Activity].getEndTime shouldBe 'undefined
    }
    "generate correct physsim plans for private cars" in {
      val persons = population.getPersons.asScala
      val veh3 = persons(Id.createPersonId("3"))
      val veh3Plan = veh3.getSelectedPlan.getPlanElements.asScala.toList
      veh3Plan.length shouldBe 5
      val initialAct :: leg1 :: activity :: leg2 :: finalDestination :: Nil = veh3Plan
      initialAct.asInstanceOf[Activity].getStartTime shouldBe 'undefined
      initialAct.asInstanceOf[Activity].getEndTime.seconds() shouldBe 25246.0
      leg1.asInstanceOf[Leg].getMode shouldBe "car"
      leg1.asInstanceOf[Leg].getDepartureTime.seconds() shouldBe 25246.0
      leg1.getAttributes.getAttribute("travel_time") shouldBe 213.0
      leg1.getAttributes.getAttribute("ended_with_double_parking") shouldBe null
      getLegLinks(leg1) should contain theSameElementsInOrderAs List(228, 206, 180, 178, 184, 102, 108)
      activity.asInstanceOf[Activity].getType shouldBe "DummyActivity"
      activity.asInstanceOf[Activity].getEndTime.seconds() shouldBe 72007
      leg2.asInstanceOf[Leg].getDepartureTime.seconds() shouldBe 72007
      leg2.getAttributes.getAttribute("travel_time") shouldBe 286.0
      finalDestination.asInstanceOf[Activity].getEndTime shouldBe 'undefined
    }
    "generate correct physsim plans for freight with double-parking" in {
      val persons = population.getPersons.asScala
      val veh = persons(Id.createPersonId("freightVehicle-2"))
      val plan = veh.getSelectedPlan.getPlanElements.asScala.toList
      plan.length shouldBe 7
      val initialAct :: leg1 :: activity1 :: leg2 :: activity2 :: leg3 :: finalDestination :: Nil = plan
      initialAct.asInstanceOf[Activity].getStartTime shouldBe 'undefined
      initialAct.asInstanceOf[Activity].getEndTime.seconds() shouldBe 21000.0
      leg1.asInstanceOf[Leg].getMode shouldBe "car"
      leg1.asInstanceOf[Leg].getDepartureTime.seconds() shouldBe 21000.0
      leg1.getAttributes.getAttribute("travel_time") shouldBe 141.0
      val leg1TripId = Option(leg1.getAttributes.getAttribute("trip_id")).map(_.toString).getOrElse("")
      leg1TripId should not be empty
      getLegLinks(leg1) should contain theSameElementsInOrderAs List(309, 308)
      leg1.getAttributes.getAttribute("ended_with_double_parking") shouldBe true
      activity1.asInstanceOf[Activity].getType shouldBe "DummyActivity"
      activity1.asInstanceOf[Activity].getEndTime.seconds() shouldBe 23404
      leg2.asInstanceOf[Leg].getDepartureTime.seconds() shouldBe 23404
      leg2.getAttributes.getAttribute("travel_time") shouldBe 285.0
      val leg2TripId = Option(leg2.getAttributes.getAttribute("trip_id")).map(_.toString).getOrElse("")
      leg2TripId should not be empty
      leg2TripId should not be leg1TripId
      getLegLinks(leg2) should contain theSameElementsInOrderAs List(268, 348, 272, 278, 260, 266, 248, 246, 302)
      leg2.getAttributes.getAttribute("ended_with_double_parking") shouldBe true
      activity2.asInstanceOf[Activity].getEndTime.seconds() shouldBe 25509
      leg3.asInstanceOf[Leg].getDepartureTime.seconds() shouldBe 25509.0
      leg3.getAttributes.getAttribute("travel_time") shouldBe 498.0
      val leg3TripId = Option(leg3.getAttributes.getAttribute("trip_id")).map(_.toString).getOrElse("")
      leg3TripId should not be empty
      leg3TripId should not be leg2TripId
      getLegLinks(leg3) should contain theSameElementsInOrderAs List(146, 152, 70, 74, 96, 90, 112, 106, 100, 186, 176,
        368, 308, 268, 348, 295)
      leg3.getAttributes.getAttribute("ended_with_double_parking") shouldBe null
      finalDestination.asInstanceOf[Activity].getEndTime shouldBe 'undefined
    }
    "synchronize rerouted routes from physsim legs into agent sim selected plans" in {
      val networkLinkIds = matsimScenario.getNetwork.getLinks.keySet().asScala.toVector
      networkLinkIds.size should be >= 4

      val agentDriverId = Id.createPersonId("sync-test-driver")
      val physsimVehicleId = Id.createPersonId("sync-test-vehicle")

      val agentRouteIds = Seq(networkLinkIds(0), networkLinkIds(1))
      val reroutedIds = Seq(networkLinkIds(2), networkLinkIds(3))

      val agentDriver =
        createPersonWithSingleCarLeg(agentDriverId, agentRouteIds, departureTime = 1000.0, travelTime = 100.0)
      matsimScenario.getPopulation.addPerson(agentDriver)

      val reroutedVehicle = createPersonWithSingleCarLeg(
        physsimVehicleId,
        reroutedIds,
        departureTime = 2222.0,
        travelTime = 333.0
      )
      val reroutedLeg = reroutedVehicle.getSelectedPlan.getPlanElements.asScala.collectFirst { case leg: Leg =>
        leg
      }.get
      reroutedLeg.getAttributes.putAttribute("driver_id", agentDriverId.toString)
      reroutedLeg.getAttributes.putAttribute("rerouted_by_multi_jdeqsim", true)
      reroutedLeg.getAttributes.putAttribute("travel_time", 333.0)
      reroutedLeg.getAttributes.putAttribute("departure_time", 2222.0)
      reroutedLeg.getAttributes.putAttribute("event_time", 2555.0)
      population.addPerson(reroutedVehicle)

      try {
        val method = classOf[AgentSimToPhysSimPlanConverter]
          .getDeclaredMethod("synchronizePhysSimRoutesToAgentSimPlans", classOf[Int])
        method.setAccessible(true)
        method.invoke(agentSimToPhysSimPlanConverter, Integer.valueOf(0))

        val updatedAgentLeg = agentDriver.getSelectedPlan.getPlanElements.asScala.collectFirst { case leg: Leg =>
          leg
        }.get
        getLegLinksAsString(updatedAgentLeg) should contain theSameElementsInOrderAs getLegLinksAsString(reroutedLeg)
        updatedAgentLeg.getAttributes.getAttribute("travel_time") shouldBe 333.0
        updatedAgentLeg.getAttributes.getAttribute("departure_time") shouldBe 2222.0
        updatedAgentLeg.getAttributes.getAttribute("event_time") shouldBe 2555.0
        updatedAgentLeg.getAttributes.getAttribute("rerouted_by_multi_jdeqsim") shouldBe true
      } finally {
        matsimScenario.getPopulation.getPersons.remove(agentDriverId)
        population.getPersons.remove(physsimVehicleId)
      }
    }
    "synchronize rerouted routes when tripId and start link match but end link differs" in {
      val networkLinkIds = matsimScenario.getNetwork.getLinks.keySet().asScala.toVector
      networkLinkIds.size should be >= 7

      val agentDriverId = Id.createPersonId("sync-test-driver-tripid")
      val physsimVehicleId = Id.createPersonId("sync-test-vehicle-tripid")

      val firstAgentRoute = Seq(networkLinkIds(0), networkLinkIds(1), networkLinkIds(2))
      val secondAgentRoute = Seq(networkLinkIds(3), networkLinkIds(4), networkLinkIds(5))
      val reroutedIdsSameStartDifferentEnd = Seq(networkLinkIds(0), networkLinkIds(6))

      val agentDriver = createPersonWithTwoCarLegs(
        agentDriverId,
        firstAgentRoute,
        secondAgentRoute,
        firstDepartureTime = 2200.0,
        secondDepartureTime = 4000.0,
        firstTravelTime = 150.0,
        secondTravelTime = 250.0,
        firstTripId = "trip-a",
        secondTripId = "trip-b"
      )
      matsimScenario.getPopulation.addPerson(agentDriver)

      val reroutedVehicle = createPersonWithSingleCarLeg(
        physsimVehicleId,
        reroutedIdsSameStartDifferentEnd,
        departureTime = 2222.0,
        travelTime = 333.0,
        tripId = Some("trip-a")
      )
      val reroutedLeg = reroutedVehicle.getSelectedPlan.getPlanElements.asScala.collectFirst { case leg: Leg =>
        leg
      }.get
      reroutedLeg.getAttributes.putAttribute("driver_id", agentDriverId.toString)
      reroutedLeg.getAttributes.putAttribute("rerouted_by_multi_jdeqsim", true)
      reroutedLeg.getAttributes.putAttribute("travel_time", 333.0)
      reroutedLeg.getAttributes.putAttribute("departure_time", 2222.0)
      reroutedLeg.getAttributes.putAttribute("event_time", 2555.0)
      population.addPerson(reroutedVehicle)

      try {
        val method = classOf[AgentSimToPhysSimPlanConverter]
          .getDeclaredMethod("synchronizePhysSimRoutesToAgentSimPlans", classOf[Int])
        method.setAccessible(true)
        method.invoke(agentSimToPhysSimPlanConverter, Integer.valueOf(0))

        val updatedAgentCarLegs = agentDriver.getSelectedPlan.getPlanElements.asScala.collect { case leg: Leg =>
          leg
        }.toVector
        updatedAgentCarLegs.size shouldBe 2
        getLegLinksAsString(updatedAgentCarLegs.head) should contain theSameElementsInOrderAs getLegLinksAsString(
          reroutedLeg
        )
        updatedAgentCarLegs.head.getAttributes.getAttribute("travel_time") shouldBe 333.0
        updatedAgentCarLegs.head.getAttributes.getAttribute("departure_time") shouldBe 2222.0
        updatedAgentCarLegs.head.getAttributes.getAttribute("event_time") shouldBe 2555.0
        updatedAgentCarLegs.head.getAttributes.getAttribute("rerouted_by_multi_jdeqsim") shouldBe true
        getLegLinksAsString(updatedAgentCarLegs(1)) should contain theSameElementsInOrderAs secondAgentRoute.map(
          _.toString
        )
      } finally {
        matsimScenario.getPopulation.getPersons.remove(agentDriverId)
        population.getPersons.remove(physsimVehicleId)
      }
    }
    "copy ActivitySim toll_choice onto matching physsim car legs and clones when enforced" in {
      val networkLinkIds = matsimScenario.getNetwork.getLinks.keySet().asScala.toVector
      networkLinkIds.size should be >= 6

      val route1 = Seq(networkLinkIds(0), networkLinkIds(1), networkLinkIds(2))
      val route2 = Seq(networkLinkIds(3), networkLinkIds(4), networkLinkIds(5))

      val driverId = Id.createPersonId("tc-driver")
      val unsetDriverId = Id.createPersonId("tc-driver-unset")
      val conflictDriverId = Id.createPersonId("tc-driver-conflict")

      val vehId = Id.createPersonId("tc-veh")
      val cloneVehId = Id.createPersonId("tc-veh_clone0")
      val unsetVehId = Id.createPersonId("tc-veh-unset")
      val conflictVehId = Id.createPersonId("tc-veh-conflict")

      val agentDriver = createPersonWithTwoCarLegs(
        driverId,
        route1,
        route2,
        firstDepartureTime = 1000.0,
        secondDepartureTime = 2000.0,
        firstTravelTime = 100.0,
        secondTravelTime = 150.0,
        firstTripId = "tc-trip-1",
        secondTripId = "tc-trip-2"
      )
      val agentDriverLegs = getCarLegs(agentDriver)
      TollChoice.writeToLeg(agentDriverLegs.head, TollChoice.Free)
      TollChoice.writeToLeg(agentDriverLegs(1), TollChoice.Toll)

      val unsetAgentDriver =
        createPersonWithSingleCarLeg(unsetDriverId, route1, departureTime = 1000.0, travelTime = 100.0, Some("u-1"))

      val conflictAgentDriver = createPersonWithSingleCarLeg(
        conflictDriverId,
        route1,
        departureTime = 1000.0,
        travelTime = 100.0,
        Some("agent-trip")
      )
      TollChoice.writeToLeg(getCarLegs(conflictAgentDriver).head, TollChoice.Toll)

      matsimScenario.getPopulation.addPerson(agentDriver)
      matsimScenario.getPopulation.addPerson(unsetAgentDriver)
      matsimScenario.getPopulation.addPerson(conflictAgentDriver)

      val converter = createConverterWithTollChoiceEnforcement(enabled = true)
      val converterPop = getConverterPopulation(converter)

      val physVeh = createPersonWithTwoCarLegs(
        vehId,
        route1,
        route2,
        firstDepartureTime = 1010.0,
        secondDepartureTime = 2020.0,
        firstTravelTime = 110.0,
        secondTravelTime = 160.0,
        firstTripId = "tc-trip-1",
        secondTripId = "tc-trip-2"
      )
      getCarLegs(physVeh).foreach(_.getAttributes.putAttribute("driver_id", driverId.toString))

      val cloneVeh = createPersonWithTwoCarLegs(
        cloneVehId,
        route1,
        route2,
        firstDepartureTime = 1400.0,
        secondDepartureTime = 2500.0,
        firstTravelTime = 110.0,
        secondTravelTime = 160.0,
        firstTripId = "tc-trip-1",
        secondTripId = "tc-trip-2"
      )
      getCarLegs(cloneVeh).foreach(_.getAttributes.putAttribute("driver_id", s"${driverId}_clone0"))

      val unsetVeh =
        createPersonWithSingleCarLeg(unsetVehId, route1, departureTime = 1000.0, travelTime = 100.0, Some("u-1"))
      getCarLegs(unsetVeh).foreach(_.getAttributes.putAttribute("driver_id", unsetDriverId.toString))

      val conflictVeh = createPersonWithSingleCarLeg(
        conflictVehId,
        route1,
        departureTime = 1000.0,
        travelTime = 100.0,
        Some("physsim-trip")
      )
      getCarLegs(conflictVeh).foreach(_.getAttributes.putAttribute("driver_id", conflictDriverId.toString))

      converterPop.addPerson(physVeh)
      converterPop.addPerson(cloneVeh)
      converterPop.addPerson(unsetVeh)
      converterPop.addPerson(conflictVeh)

      try {
        val resultPop = converter.generatePopulation()
        val physLegs = getCarLegs(resultPop.getPersons.get(vehId))
        TollChoice.fromLeg(physLegs.head) shouldBe Some(TollChoice.Free)
        TollChoice.fromLeg(physLegs(1)) shouldBe Some(TollChoice.Toll)

        val cloneLegs = getCarLegs(resultPop.getPersons.get(cloneVehId))
        TollChoice.fromLeg(cloneLegs.head) shouldBe Some(TollChoice.Free)
        TollChoice.fromLeg(cloneLegs(1)) shouldBe Some(TollChoice.Toll)

        val unsetLegs = getCarLegs(resultPop.getPersons.get(unsetVehId))
        TollChoice.fromLeg(unsetLegs.head) shouldBe None
        unsetLegs.head.getAttributes.getAttribute(TollChoice.LegAttributeName) shouldBe null

        val conflictLegs = getCarLegs(resultPop.getPersons.get(conflictVehId))
        TollChoice.fromLeg(conflictLegs.head) shouldBe None
        conflictLegs.head.getAttributes.getAttribute(TollChoice.LegAttributeName) shouldBe null

        // Source agentSim legs remain unchanged.
        TollChoice.fromLeg(agentDriverLegs.head) shouldBe Some(TollChoice.Free)
        TollChoice.fromLeg(agentDriverLegs(1)) shouldBe Some(TollChoice.Toll)
      } finally {
        matsimScenario.getPopulation.getPersons.remove(driverId)
        matsimScenario.getPopulation.getPersons.remove(unsetDriverId)
        matsimScenario.getPopulation.getPersons.remove(conflictDriverId)
      }
    }
    "not copy ActivitySim toll_choice onto physsim car legs when enforcement is disabled" in {
      val networkLinkIds = matsimScenario.getNetwork.getLinks.keySet().asScala.toVector
      networkLinkIds.size should be >= 3

      val route1 = Seq(networkLinkIds(0), networkLinkIds(1), networkLinkIds(2))
      val driverId = Id.createPersonId("tc-disabled-driver")
      val vehId = Id.createPersonId("tc-disabled-veh")

      val agentDriver =
        createPersonWithSingleCarLeg(driverId, route1, departureTime = 1000.0, travelTime = 100.0, Some("d-1"))
      TollChoice.writeToLeg(getCarLegs(agentDriver).head, TollChoice.Free)
      matsimScenario.getPopulation.addPerson(agentDriver)

      val converter = createConverterWithTollChoiceEnforcement(enabled = false)
      val converterPop = getConverterPopulation(converter)

      val physVeh =
        createPersonWithSingleCarLeg(vehId, route1, departureTime = 1000.0, travelTime = 100.0, Some("d-1"))
      getCarLegs(physVeh).foreach(_.getAttributes.putAttribute("driver_id", driverId.toString))
      converterPop.addPerson(physVeh)

      try {
        val resultPop = converter.generatePopulation()
        val physLeg = getCarLegs(resultPop.getPersons.get(vehId)).head
        TollChoice.fromLeg(physLeg) shouldBe None
        physLeg.getAttributes.getAttribute(TollChoice.LegAttributeName) shouldBe null
      } finally {
        matsimScenario.getPopulation.getPersons.remove(driverId)
      }
    }
    "propagate toll_choice from car_hov2 and car_hov3 agentSim legs onto physsim car legs" in {
      val networkLinkIds = matsimScenario.getNetwork.getLinks.keySet().asScala.toVector
      networkLinkIds.size should be >= 6

      val route1 = Seq(networkLinkIds(0), networkLinkIds(1), networkLinkIds(2))
      val route2 = Seq(networkLinkIds(3), networkLinkIds(4), networkLinkIds(5))
      val driverId = Id.createPersonId("tc-hov-driver")
      val vehId = Id.createPersonId("tc-hov-veh")

      val agentDriver = createPersonWithTwoCarLegs(
        driverId,
        route1,
        route2,
        firstDepartureTime = 1000.0,
        secondDepartureTime = 2000.0,
        firstTravelTime = 100.0,
        secondTravelTime = 150.0,
        firstTripId = "hov-trip-1",
        secondTripId = "hov-trip-2"
      )
      val agentLegs = agentDriver.getSelectedPlan.getPlanElements.asScala.collect { case leg: Leg => leg }.toVector
      agentLegs.head.setMode("car_hov2")
      TollChoice.writeToLeg(agentLegs.head, TollChoice.Free)
      agentLegs(1).setMode("car_hov3")
      TollChoice.writeToLeg(agentLegs(1), TollChoice.Toll)
      matsimScenario.getPopulation.addPerson(agentDriver)

      val converter = createConverterWithTollChoiceEnforcement(enabled = true)
      val converterPop = getConverterPopulation(converter)

      val physVeh = createPersonWithTwoCarLegs(
        vehId,
        route1,
        route2,
        firstDepartureTime = 1000.0,
        secondDepartureTime = 2000.0,
        firstTravelTime = 100.0,
        secondTravelTime = 150.0,
        firstTripId = "hov-trip-1",
        secondTripId = "hov-trip-2"
      )
      getCarLegs(physVeh).foreach(_.getAttributes.putAttribute("driver_id", driverId.toString))
      converterPop.addPerson(physVeh)

      try {
        val resultPop = converter.generatePopulation()
        val physLegs = getCarLegs(resultPop.getPersons.get(vehId))
        TollChoice.fromLeg(physLegs.head) shouldBe Some(TollChoice.Free)
        TollChoice.fromLeg(physLegs(1)) shouldBe Some(TollChoice.Toll)
      } finally {
        matsimScenario.getPopulation.getPersons.remove(driverId)
      }
    }
    "match exact trip_id for clones with fewer legs and >180s shift, partial overlap, and null agentSim route" in {
      val networkLinkIds = matsimScenario.getNetwork.getLinks.keySet().asScala.toVector
      networkLinkIds.size should be >= 6

      val route1 = Seq(networkLinkIds(0), networkLinkIds(1), networkLinkIds(2))
      val route2 = Seq(networkLinkIds(3), networkLinkIds(4), networkLinkIds(5))

      val shiftDriverId = Id.createPersonId("tc-shift-driver")
      val shiftCloneVehId = Id.createPersonId("tc-shift-veh_clone0")
      val overlapDriverId = Id.createPersonId("tc-overlap-driver")
      val overlapVehId = Id.createPersonId("tc-overlap-veh")
      val nullRouteDriverId = Id.createPersonId("tc-null-route-driver")
      val nullRouteVehId = Id.createPersonId("tc-null-route-veh")
      val syntheticDriverId = Id.createPersonId("tc-synth-driver")
      val syntheticVehId = Id.createPersonId("tc-synth-veh")

      // Base driver has 2 legs; clone has 1 leg shifted by +600s (>180s tolerance).
      val shiftAgent = createPersonWithTwoCarLegs(
        shiftDriverId,
        route1,
        route2,
        firstDepartureTime = 1000.0,
        secondDepartureTime = 2000.0,
        firstTravelTime = 100.0,
        secondTravelTime = 150.0,
        firstTripId = "shift-1",
        secondTripId = "shift-2"
      )
      TollChoice.writeToLeg(getCarLegs(shiftAgent)(1), TollChoice.Toll)

      // Equal-size lists with partially overlapping trip_ids: [t1, t2] vs [t2, t3].
      val overlapAgent = createPersonWithTwoCarLegs(
        overlapDriverId,
        route1,
        route2,
        firstDepartureTime = 1000.0,
        secondDepartureTime = 2000.0,
        firstTravelTime = 100.0,
        secondTravelTime = 150.0,
        firstTripId = "t1",
        secondTripId = "t2"
      )
      val overlapAgentLegs = getCarLegs(overlapAgent)
      TollChoice.writeToLeg(overlapAgentLegs.head, TollChoice.Free)
      TollChoice.writeToLeg(overlapAgentLegs(1), TollChoice.Toll)

      // Base driver has 2 legs where matched leg has null route; physsim has 1 leg.
      val nullRouteAgent = createPersonWithTwoCarLegs(
        nullRouteDriverId,
        route1,
        route2,
        firstDepartureTime = 1000.0,
        secondDepartureTime = 2000.0,
        firstTravelTime = 100.0,
        secondTravelTime = 150.0,
        firstTripId = "nr-1",
        secondTripId = "nr-2"
      )
      val nullRouteAgentLegs = getCarLegs(nullRouteAgent)
      nullRouteAgentLegs.head.setRoute(null)
      TollChoice.writeToLeg(nullRouteAgentLegs.head, TollChoice.Free)

      // Equal-size lists with synthetic "depSeq:" trip_id on physsim, null on agentSim, and mismatched OD/time.
      val syntheticAgent = createPersonWithSingleCarLeg(
        syntheticDriverId,
        route1,
        departureTime = 1000.0,
        travelTime = 100.0,
        tripId = None
      )
      TollChoice.writeToLeg(getCarLegs(syntheticAgent).head, TollChoice.Toll)

      matsimScenario.getPopulation.addPerson(shiftAgent)
      matsimScenario.getPopulation.addPerson(overlapAgent)
      matsimScenario.getPopulation.addPerson(nullRouteAgent)
      matsimScenario.getPopulation.addPerson(syntheticAgent)

      val converter = createConverterWithTollChoiceEnforcement(enabled = true)
      val converterPop = getConverterPopulation(converter)

      val shiftCloneVeh = createPersonWithSingleCarLeg(
        shiftCloneVehId,
        route2,
        departureTime = 2600.0,
        travelTime = 150.0,
        tripId = Some("shift-2")
      )
      getCarLegs(shiftCloneVeh).foreach(_.getAttributes.putAttribute("driver_id", s"${shiftDriverId}_clone0"))

      val overlapVeh = createPersonWithTwoCarLegs(
        overlapVehId,
        route2,
        route1,
        firstDepartureTime = 2000.0,
        secondDepartureTime = 3000.0,
        firstTravelTime = 150.0,
        secondTravelTime = 100.0,
        firstTripId = "t2",
        secondTripId = "t3"
      )
      getCarLegs(overlapVeh).foreach(_.getAttributes.putAttribute("driver_id", overlapDriverId.toString))

      val nullRouteVeh = createPersonWithSingleCarLeg(
        nullRouteVehId,
        route1,
        departureTime = 1050.0,
        travelTime = 100.0,
        tripId = Some("nr-1")
      )
      getCarLegs(nullRouteVeh).foreach(_.getAttributes.putAttribute("driver_id", nullRouteDriverId.toString))

      val syntheticVeh = createPersonWithSingleCarLeg(
        syntheticVehId,
        route2,
        departureTime = 5000.0,
        travelTime = 100.0,
        tripId = Some("depSeq:1")
      )
      getCarLegs(syntheticVeh).foreach(_.getAttributes.putAttribute("driver_id", syntheticDriverId.toString))

      converterPop.addPerson(shiftCloneVeh)
      converterPop.addPerson(overlapVeh)
      converterPop.addPerson(nullRouteVeh)
      converterPop.addPerson(syntheticVeh)

      try {
        val resultPop = converter.generatePopulation()
        TollChoice.fromLeg(getCarLegs(resultPop.getPersons.get(shiftCloneVehId)).head) shouldBe Some(TollChoice.Toll)

        val overlapPhysLegs = getCarLegs(resultPop.getPersons.get(overlapVehId))
        TollChoice.fromLeg(overlapPhysLegs.head) shouldBe Some(TollChoice.Toll)
        TollChoice.fromLeg(overlapPhysLegs(1)) shouldBe None

        TollChoice.fromLeg(getCarLegs(resultPop.getPersons.get(nullRouteVehId)).head) shouldBe Some(TollChoice.Free)

        TollChoice.fromLeg(getCarLegs(resultPop.getPersons.get(syntheticVehId)).head) shouldBe None
      } finally {
        matsimScenario.getPopulation.getPersons.remove(shiftDriverId)
        matsimScenario.getPopulation.getPersons.remove(overlapDriverId)
        matsimScenario.getPopulation.getPersons.remove(nullRouteDriverId)
        matsimScenario.getPopulation.getPersons.remove(syntheticDriverId)
      }
    }
    "preserve toll_choice on agentSim legs during route synchronization" in {
      val networkLinkIds = matsimScenario.getNetwork.getLinks.keySet().asScala.toVector
      networkLinkIds.size should be >= 4

      val agentDriverId = Id.createPersonId("sync-tc-driver")
      val physsimVehicleId = Id.createPersonId("sync-tc-vehicle")

      val agentDriver = createPersonWithSingleCarLeg(
        agentDriverId,
        Seq(networkLinkIds(0), networkLinkIds(1)),
        departureTime = 1000.0,
        travelTime = 100.0
      )
      val agentLeg = getCarLegs(agentDriver).head
      TollChoice.writeToLeg(agentLeg, TollChoice.Free)
      matsimScenario.getPopulation.addPerson(agentDriver)

      val reroutedVehicle = createPersonWithSingleCarLeg(
        physsimVehicleId,
        Seq(networkLinkIds(2), networkLinkIds(3)),
        departureTime = 1010.0,
        travelTime = 120.0
      )
      val reroutedLeg = getCarLegs(reroutedVehicle).head
      reroutedLeg.getAttributes.putAttribute("driver_id", agentDriverId.toString)
      reroutedLeg.getAttributes.putAttribute("rerouted_by_multi_jdeqsim", true)
      reroutedLeg.getAttributes.putAttribute("event_time", 1130.0)
      population.addPerson(reroutedVehicle)

      try {
        val method = classOf[AgentSimToPhysSimPlanConverter]
          .getDeclaredMethod("synchronizePhysSimRoutesToAgentSimPlans", classOf[Int])
        method.setAccessible(true)
        method.invoke(agentSimToPhysSimPlanConverter, Integer.valueOf(0))

        TollChoice.fromLeg(agentLeg) shouldBe Some(TollChoice.Free)
        agentLeg.getAttributes.getAttribute("rerouted_by_multi_jdeqsim") shouldBe true
      } finally {
        matsimScenario.getPopulation.getPersons.remove(agentDriverId)
        population.getPersons.remove(physsimVehicleId)
      }
    }
  }

  private def createConverterWithTollChoiceEnforcement(enabled: Boolean): AgentSimToPhysSimPlanConverter = {
    val obs = new BeamConfigChangesObservable(execCfg.beamConfig, Some(configPath))
    val converter = new AgentSimToPhysSimPlanConverter(
      new EventsManagerImpl,
      beamScenario.transportNetwork,
      beamSvc.matsimServices.getControlerIO,
      matsimScenario,
      beamSvc,
      obs,
      None
    )
    val updatedConfig = BeamConfig(
      beamTypesafeConfig
        .withValue(
          "beam.agentsim.agents.modalBehaviors.enforceActivitySimTollChoice",
          ConfigValueFactory.fromAnyRef(enabled)
        )
        .resolve()
    )
    converter.update(obs, updatedConfig)
    converter
  }

  private def getConverterPopulation(converter: AgentSimToPhysSimPlanConverter): Population = {
    val field = classOf[AgentSimToPhysSimPlanConverter].getDeclaredField("jdeqsimPopulation")
    field.setAccessible(true)
    field.get(converter).asInstanceOf[Population]
  }

  private def getCarLegs(person: Person): Vector[Leg] =
    person.getSelectedPlan.getPlanElements.asScala.collect {
      case leg: Leg if leg.getMode.equalsIgnoreCase("car") => leg
    }.toVector

  private def createPersonWithSingleCarLeg(
    personId: Id[Person],
    routeLinkIds: Seq[Id[Link]],
    departureTime: Double,
    travelTime: Double,
    tripId: Option[String] = None
  ): Person = {
    val factory = matsimScenario.getPopulation.getFactory
    val person = factory.createPerson(personId)
    val plan = factory.createPlan()
    plan.setPerson(person)
    person.addPlan(plan)
    person.setSelectedPlan(plan)

    val origin = factory.createActivityFromLinkId("DummyActivity", routeLinkIds.head)
    origin.setEndTime(departureTime)
    plan.addActivity(origin)

    val leg = factory.createLeg("car")
    val route = RouteUtils.createNetworkRoute(routeLinkIds.asJava, matsimScenario.getNetwork)
    route.setTravelTime(travelTime)
    route.setDistance(1000.0)
    leg.setRoute(route)
    leg.setDepartureTime(departureTime)
    leg.setTravelTime(travelTime)
    leg.getAttributes.putAttribute("travel_time", travelTime)
    leg.getAttributes.putAttribute("departure_time", departureTime)
    tripId.foreach(value => leg.getAttributes.putAttribute("trip_id", value))
    plan.addLeg(leg)

    val destination = factory.createActivityFromLinkId("DummyActivity", routeLinkIds.last)
    plan.addActivity(destination)
    person
  }

  private def createPersonWithTwoCarLegs(
    personId: Id[Person],
    firstRouteLinkIds: Seq[Id[Link]],
    secondRouteLinkIds: Seq[Id[Link]],
    firstDepartureTime: Double,
    secondDepartureTime: Double,
    firstTravelTime: Double,
    secondTravelTime: Double,
    firstTripId: String,
    secondTripId: String
  ): Person = {
    val factory = matsimScenario.getPopulation.getFactory
    val person = factory.createPerson(personId)
    val plan = factory.createPlan()
    plan.setPerson(person)
    person.addPlan(plan)
    person.setSelectedPlan(plan)

    val origin = factory.createActivityFromLinkId("DummyActivity", firstRouteLinkIds.head)
    origin.setEndTime(firstDepartureTime)
    plan.addActivity(origin)

    val firstLeg = factory.createLeg("car")
    val firstRoute = RouteUtils.createNetworkRoute(firstRouteLinkIds.asJava, matsimScenario.getNetwork)
    firstRoute.setTravelTime(firstTravelTime)
    firstRoute.setDistance(1000.0)
    firstLeg.setRoute(firstRoute)
    firstLeg.setDepartureTime(firstDepartureTime)
    firstLeg.setTravelTime(firstTravelTime)
    firstLeg.getAttributes.putAttribute("travel_time", firstTravelTime)
    firstLeg.getAttributes.putAttribute("departure_time", firstDepartureTime)
    firstLeg.getAttributes.putAttribute("trip_id", firstTripId)
    plan.addLeg(firstLeg)

    val middle = factory.createActivityFromLinkId("DummyActivity", firstRouteLinkIds.last)
    middle.setEndTime(secondDepartureTime)
    plan.addActivity(middle)

    val secondLeg = factory.createLeg("car")
    val secondRoute = RouteUtils.createNetworkRoute(secondRouteLinkIds.asJava, matsimScenario.getNetwork)
    secondRoute.setTravelTime(secondTravelTime)
    secondRoute.setDistance(1000.0)
    secondLeg.setRoute(secondRoute)
    secondLeg.setDepartureTime(secondDepartureTime)
    secondLeg.setTravelTime(secondTravelTime)
    secondLeg.getAttributes.putAttribute("travel_time", secondTravelTime)
    secondLeg.getAttributes.putAttribute("departure_time", secondDepartureTime)
    secondLeg.getAttributes.putAttribute("trip_id", secondTripId)
    plan.addLeg(secondLeg)

    val destination = factory.createActivityFromLinkId("DummyActivity", secondRouteLinkIds.last)
    plan.addActivity(destination)
    person
  }

  private def getLegLinksAsString(leg: Leg): Seq[String] = {
    val route = leg.getRoute.asInstanceOf[NetworkRoute]
    val allLinks = route.getStartLinkId +: route.getLinkIds.asScala :+ route.getEndLinkId
    allLinks.map(_.toString)
  }

  private def getLegLinks(leg: PlanElement): Seq[Int] = {
    val route = leg.asInstanceOf[Leg].getRoute.asInstanceOf[NetworkRoute]
    val allLinks = route.getStartLinkId +: route.getLinkIds.asScala :+ route.getEndLinkId
    allLinks.map(_.toString.toInt)
  }
}
