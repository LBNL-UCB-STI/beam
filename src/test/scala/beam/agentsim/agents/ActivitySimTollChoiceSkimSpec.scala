package beam.agentsim.agents

import beam.router.Modes.BeamMode
import beam.router.TollChoice
import beam.router.skim.ActivitySimPathType
import org.matsim.core.population.PopulationUtils
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class ActivitySimTollChoiceSkimSpec extends AnyWordSpec with Matchers {

  private def makeLeg(mode: String, tollChoice: Option[TollChoice]) = {
    val leg = PopulationUtils.createLeg(mode)
    tollChoice.foreach(tc => TollChoice.writeToLeg(leg, tc))
    leg
  }

  "PersonAgent.resolveActivitySimTollAttribution" should {
    "record SOV with BTOLL for TollChoice.Free on personal car legs when enforced" in {
      for {
        mode           <- Seq("car", "car_hov2", "car_hov3")
        tripClassifier <- Seq(BeamMode.CAR, BeamMode.CAR_HOV2, BeamMode.CAR_HOV3)
      } {
        val (pathTypeOverride, btoll, vtoll) = PersonAgent.resolveActivitySimTollAttribution(
          enforceActivitySimTollChoice = true,
          plannedLeg = Some(makeLeg(mode, Some(TollChoice.Free))),
          tripClassifier = tripClassifier,
          tollInDollars = 2.5
        )
        pathTypeOverride shouldBe Some(ActivitySimPathType.SOV)
        btoll shouldBe 250.0
        vtoll shouldBe 0.0
      }
    }

    "record SOVTOLL with VTOLL for TollChoice.Toll on personal car legs when enforced" in {
      for {
        mode           <- Seq("car", "car_hov2", "car_hov3")
        tripClassifier <- Seq(BeamMode.CAR, BeamMode.CAR_HOV2, BeamMode.CAR_HOV3)
      } {
        val (pathTypeOverride, btoll, vtoll) = PersonAgent.resolveActivitySimTollAttribution(
          enforceActivitySimTollChoice = true,
          plannedLeg = Some(makeLeg(mode, Some(TollChoice.Toll))),
          tripClassifier = tripClassifier,
          tollInDollars = 4.25
        )
        pathTypeOverride shouldBe Some(ActivitySimPathType.SOVTOLL)
        btoll shouldBe 0.0
        vtoll shouldBe 425.0
      }
    }

    "ignore toll_choice on non-chosen non-car alternatives (sendNonChosenTripsToSkimmer = true)" in {
      val plannedCarLeg = Some(makeLeg("car", Some(TollChoice.Toll)))
      for (
        nonCarMode <- Seq(
          BeamMode.RIDE_HAIL,
          BeamMode.WALK,
          BeamMode.BIKE,
          BeamMode.WALK_TRANSIT,
          BeamMode.DRIVE_TRANSIT,
          BeamMode.CAV,
          BeamMode.HOV2_TELEPORTATION,
          BeamMode.HOV3_TELEPORTATION
        )
      ) {
        val (pathTypeOverride, btoll, vtoll) = PersonAgent.resolveActivitySimTollAttribution(
          enforceActivitySimTollChoice = true,
          plannedLeg = plannedCarLeg,
          tripClassifier = nonCarMode,
          tollInDollars = 3.0
        )
        pathTypeOverride shouldBe None
        btoll shouldBe 300.0
        vtoll shouldBe 0.0
      }
    }

    "ignore toll_choice on HOV*_TELEPORTATION legs to avoid double-counting auto skims" in {
      for (teleMode <- Seq(BeamMode.HOV2_TELEPORTATION.value, BeamMode.HOV3_TELEPORTATION.value)) {
        val (pathTypeOverride, btoll, vtoll) = PersonAgent.resolveActivitySimTollAttribution(
          enforceActivitySimTollChoice = true,
          plannedLeg = Some(makeLeg(teleMode, Some(TollChoice.Toll))),
          tripClassifier = BeamMode.CAR,
          tollInDollars = 3.0
        )
        pathTypeOverride shouldBe None
        btoll shouldBe 300.0
        vtoll shouldBe 0.0
      }
    }

    "preserve legacy pathTypeOverride = None and BTOLL when enforceActivitySimTollChoice = false" in {
      val (pathTypeOverride, btoll, vtoll) = PersonAgent.resolveActivitySimTollAttribution(
        enforceActivitySimTollChoice = false,
        plannedLeg = Some(makeLeg("car", Some(TollChoice.Toll))),
        tripClassifier = BeamMode.CAR,
        tollInDollars = 5.0
      )
      pathTypeOverride shouldBe None
      btoll shouldBe 500.0
      vtoll shouldBe 0.0
    }
  }
}
