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
      buildRequest(freeLeg, enforceActivitySimTollChoice = true).tollChoice shouldBe Some(TollChoice.Free)

      val tollLeg = PopulationUtils.createLeg("car")
      TollChoice.writeToLeg(tollLeg, TollChoice.Toll)
      buildRequest(tollLeg, enforceActivitySimTollChoice = true).tollChoice shouldBe Some(TollChoice.Toll)
    }

    "forward None when leg has no toll_choice attribute even if enforcement is true" in {
      val leg = PopulationUtils.createLeg("car")
      buildRequest(leg, enforceActivitySimTollChoice = true).tollChoice shouldBe None
    }

    "forward None when enforceActivitySimTollChoice is false" in {
      val freeLeg = PopulationUtils.createLeg("car")
      TollChoice.writeToLeg(freeLeg, TollChoice.Free)
      buildRequest(freeLeg, enforceActivitySimTollChoice = false).tollChoice shouldBe None

      val tollLeg = PopulationUtils.createLeg("car")
      TollChoice.writeToLeg(tollLeg, TollChoice.Toll)
      buildRequest(tollLeg, enforceActivitySimTollChoice = false).tollChoice shouldBe None
    }
  }
}
