package beam.physsim.jdeqsim

import beam.agentsim.agents.vehicles.BeamVehicleType
import beam.agentsim.agents.vehicles.VehicleProtocol.StreetVehicle
import beam.agentsim.events.SpaceTime
import beam.router.Modes.BeamMode.CAR
import beam.router.TollChoice
import org.matsim.api.core.v01.population.Leg
import org.matsim.api.core.v01.{Coord, Id}
import org.matsim.core.population.PopulationUtils
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

class ReRouterTollChoiceSpec extends AnyWordSpecLike with Matchers {

  private def buildRequest(leg: Leg, enforceActivitySimTollChoice: Boolean) = {
    val personId = Id.createPersonId("rerouter-tc-person")
    val streetVehicle = StreetVehicle(
      id = Id.createVehicleId("rerouter-tc-car"),
      vehicleTypeId = Id.create("Car", classOf[BeamVehicleType]),
      locationUTM = SpaceTime(new Coord(0.0, 0.0), 3600),
      mode = CAR,
      asDriver = true,
      needsToCalculateCost = true
    )
    ReRouter.buildRoutingRequest(
      originUTM = new Coord(0.0, 0.0),
      destinationUTM = new Coord(1000.0, 1000.0),
      departureTime = 3600,
      personId = personId,
      streetVehicles = Vector(streetVehicle),
      attributesOfIndividual = None,
      leg = leg,
      enforceActivitySimTollChoice = enforceActivitySimTollChoice
    )
  }

  "ReRouter.buildRoutingRequest" must {
    "forward TollChoice.Free and TollChoice.Toll when enforceActivitySimTollChoice is true" in {
      val freeLeg = PopulationUtils.createLeg("car")
      TollChoice.writeToLeg(freeLeg, TollChoice.Free)
      val freeReq = buildRequest(freeLeg, enforceActivitySimTollChoice = true)
      freeReq.tollChoice shouldBe Some(TollChoice.Free)
      freeReq.timeValueOfMoney shouldBe TollChoice.Free.timeValueOfMoney

      val tollLeg = PopulationUtils.createLeg("car")
      TollChoice.writeToLeg(tollLeg, TollChoice.Toll)
      val tollReq = buildRequest(tollLeg, enforceActivitySimTollChoice = true)
      tollReq.tollChoice shouldBe Some(TollChoice.Toll)
      tollReq.timeValueOfMoney shouldBe TollChoice.Toll.timeValueOfMoney
    }

    "forward None when leg has no toll_choice attribute even if enforcement is true" in {
      val leg = PopulationUtils.createLeg("car")
      val req = buildRequest(leg, enforceActivitySimTollChoice = true)
      req.tollChoice shouldBe None
      req.timeValueOfMoney shouldBe req.agentTimeValueOfMoney
    }

    "forward None when enforceActivitySimTollChoice is false" in {
      val freeLeg = PopulationUtils.createLeg("car")
      TollChoice.writeToLeg(freeLeg, TollChoice.Free)
      val freeReq = buildRequest(freeLeg, enforceActivitySimTollChoice = false)
      freeReq.tollChoice shouldBe None
      freeReq.timeValueOfMoney shouldBe freeReq.agentTimeValueOfMoney

      val tollLeg = PopulationUtils.createLeg("car")
      TollChoice.writeToLeg(tollLeg, TollChoice.Toll)
      val tollReq = buildRequest(tollLeg, enforceActivitySimTollChoice = false)
      tollReq.tollChoice shouldBe None
      tollReq.timeValueOfMoney shouldBe tollReq.agentTimeValueOfMoney
    }
  }
}
