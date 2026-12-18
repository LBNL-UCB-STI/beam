package beam.utils.scenario.urbansim.censusblock.merger

import beam.router.TollChoice
import beam.sim.config.BeamConfig
import beam.utils.BeamConfigUtils
import beam.utils.TestConfigUtils.testConfig
import com.typesafe.config.ConfigFactory
import beam.utils.scenario.PlanElement
import beam.utils.scenario.urbansim.censusblock.entities.{ActivityType, InputPlanElement}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class PlanMergerSpec extends AnyWordSpec with Matchers {

  private def makeInputLeg(
    personId: String,
    tripMode: Option[String],
    tollChoice: Option[TollChoice] = None
  ): InputPlanElement =
    InputPlanElement(
      tripId = Some("trip_1"),
      tourId = Some("tour_1"),
      personId = personId,
      planElementIndex = 1,
      activityElement = ActivityType.determineActivity("leg"),
      tripMode = tripMode,
      ActivityType = None,
      x = None,
      y = None,
      departureTime = None,
      tollChoice = tollChoice
    )

  "PlanMerger" should {
    "populate TollChoice from modeTollChoiceMap while preserving modeMap output" in {
      val templateConfig = ConfigFactory.parseResources("beam-template.conf")
      val beamConfig = BeamConfig(
        testConfig("test/input/beamville/beam.conf")
          .withValue("beam.exchange.scenario.modeMap", templateConfig.getValue("beam.exchange.scenario.modeMap"))
          .withValue(
            "beam.exchange.scenario.modeTollChoiceMap",
            templateConfig.getValue("beam.exchange.scenario.modeTollChoiceMap")
          )
          .resolve()
      )
      val modeMap = BeamConfigUtils.parseListToMap(beamConfig.beam.exchange.scenario.modeMap.getOrElse(List.empty))
      val modeTollChoiceMap =
        TollChoice.parseModeTollChoiceMap(beamConfig.beam.exchange.scenario.modeTollChoiceMap)

      val merger = new PlanMerger(modeMap, modeTollChoiceMap)
      val inputs = Iterator(
        makeInputLeg("p1", Some("DRIVEALONEFREE")),
        makeInputLeg("p2", Some("DRIVEALONEPAY")),
        makeInputLeg("p3", Some("SHARED2FREE")),
        makeInputLeg("p4", Some("SHARED2PAY")),
        makeInputLeg("p5", Some("SHARED3FREE")),
        makeInputLeg("p6", Some("SHARED3PAY")),
        makeInputLeg("p7", Some("SOV")),
        makeInputLeg("p8", Some("SOVTOLL")),
        makeInputLeg("p9", Some("HOV2")),
        makeInputLeg("p10", Some("HOV2TOLL")),
        makeInputLeg("p11", Some("HOV3")),
        makeInputLeg("p12", Some("HOV3TOLL")),
        makeInputLeg("p13", Some("  drivealonepay  ")),
        makeInputLeg("p14", Some("WALK"))
      )

      val results: Seq[PlanElement] = merger.merge(inputs).toSeq
      results.map(r => (r.personId.id, r.legMode, r.tollChoice)) shouldBe Seq(
        ("p1", Some("car"), Some(TollChoice.Free)),
        ("p2", Some("car"), Some(TollChoice.Toll)),
        ("p3", Some("hov2"), Some(TollChoice.Free)),
        ("p4", Some("hov2"), Some(TollChoice.Toll)),
        ("p5", Some("hov3"), Some(TollChoice.Free)),
        ("p6", Some("hov3"), Some(TollChoice.Toll)),
        ("p7", Some("SOV"), Some(TollChoice.Free)),
        ("p8", Some("SOVTOLL"), Some(TollChoice.Toll)),
        ("p9", Some("HOV2"), Some(TollChoice.Free)),
        ("p10", Some("HOV2TOLL"), Some(TollChoice.Toll)),
        ("p11", Some("HOV3"), Some(TollChoice.Free)),
        ("p12", Some("HOV3TOLL"), Some(TollChoice.Toll)),
        ("p13", Some("  drivealonepay  "), Some(TollChoice.Toll)),
        ("p14", Some("walk"), None)
      )
    }

    "preserve backwards compatibility with generic modes and empty modeTollChoiceMap" in {
      val merger = new PlanMerger(Map("car" -> "car", "hov2" -> "hov2"))
      val inputs = Iterator(
        makeInputLeg("p1", Some("car")),
        makeInputLeg("p2", Some("DRIVEALONEPAY")),
        makeInputLeg("p3", Some("car"), tollChoice = Some(TollChoice.Free))
      )

      val results = merger.merge(inputs).toSeq
      results.map(r => (r.personId.id, r.legMode, r.tollChoice)) shouldBe Seq(
        ("p1", Some("car"), None),
        ("p2", Some("DRIVEALONEPAY"), None),
        ("p3", Some("car"), Some(TollChoice.Free))
      )
    }
  }
}
