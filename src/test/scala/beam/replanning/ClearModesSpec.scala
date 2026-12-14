package beam.replanning

import beam.replanning.utilitybased.{ChainBasedTourVehicleAllocator, ChangeModeForTour}
import beam.router.Modes.BeamMode
import beam.router.TollChoice
import beam.sim.config.BeamConfig
import beam.sim.{BeamScenario, BeamServices}
import beam.utils.TestConfigUtils.testConfig
import com.typesafe.config.ConfigValueFactory
import org.matsim.api.core.v01.population.{Leg, Person, Plan}
import org.matsim.api.core.v01.{Coord, Id}
import org.matsim.core.config.ConfigUtils
import org.matsim.core.population.PopulationUtils
import org.matsim.core.scenario.ScenarioUtils
import org.mockito.Mockito._
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import scala.collection.JavaConverters._

class ClearModesSpec extends AnyWordSpec with Matchers {

  private def createPersonWithCarPlan(id: String, tollChoice: TollChoice): (Person, Leg) = {
    val person = PopulationUtils.getFactory.createPerson(Id.createPersonId(id))
    val plan = PopulationUtils.createPlan(person)
    val home = PopulationUtils.createAndAddActivityFromCoord(plan, "Home", new Coord(0.0, 0.0))
    home.setLinkId(Id.createLinkId("1"))
    home.setEndTime(28800.0)
    val leg = PopulationUtils.createLeg("car")
    TollChoice.writeToLeg(leg, tollChoice)
    plan.addLeg(leg)
    val work = PopulationUtils.createAndAddActivityFromCoord(plan, "Work", new Coord(1000.0, 0.0))
    work.setLinkId(Id.createLinkId("2"))
    work.setEndTime(57600.0)
    val returnLeg = PopulationUtils.createLeg("car")
    TollChoice.writeToLeg(returnLeg, tollChoice)
    plan.addLeg(returnLeg)
    val endHome = PopulationUtils.createAndAddActivityFromCoord(plan, "Home", new Coord(0.0, 0.0))
    endHome.setLinkId(Id.createLinkId("1"))
    person.addPlan(plan)
    person.setSelectedPlan(plan)
    (person, leg)
  }

  "ClearModes" should {
    "clear toll_choice from all legs when clearing modes" in {
      val (person, _) = createPersonWithCarPlan("p_clear", TollChoice.Toll)
      new ClearModes().run(person)

      val legs = person.getSelectedPlan.getPlanElements.asScala.collect { case l: Leg => l }
      legs should not be empty
      legs.foreach { leg =>
        leg.getMode shouldBe ""
        TollChoice.fromLeg(leg) shouldBe None
      }
    }
  }

  "ModeIterationPlanCleaner" should {
    "clear toll_choice when clearing matching modes" in {
      val scenario = ScenarioUtils.createScenario(ConfigUtils.createConfig())
      val (person, _) = createPersonWithCarPlan("p_cleaner", TollChoice.Free)
      scenario.getPopulation.addPerson(person)

      val config = testConfig("test/input/beamville/beam.conf")
        .withValue(
          "beam.replanning.clearModes.modes",
          ConfigValueFactory.fromIterable(java.util.Collections.singletonList("car"))
        )
        .withValue("beam.replanning.clearModes.iteration", ConfigValueFactory.fromAnyRef(0))
        .withValue("beam.replanning.clearModes.strategy", ConfigValueFactory.fromAnyRef("AtBeginningOfIteration"))
        .resolve()
      val cleaner = new ModeIterationPlanCleaner(BeamConfig(config), scenario)
      cleaner.clearModesAccordingToStrategy(0)

      val legs = person.getSelectedPlan.getPlanElements.asScala.collect { case l: Leg => l }
      legs.foreach { leg =>
        leg.getMode shouldBe ""
        TollChoice.fromLeg(leg) shouldBe None
      }
    }
  }

  "ChangeModeForTour" should {
    "clear toll_choice from tour legs when changing mode" in {
      val config = testConfig("test/input/beamville/beam.conf").resolve()
      val beamConfig = BeamConfig(config)
      val beamServices = mock(classOf[BeamServices])
      when(beamServices.beamConfig).thenReturn(beamConfig)
      val beamScenario = mock(classOf[BeamScenario])

      val allocator = mock(classOf[ChainBasedTourVehicleAllocator])
      val (person, _) = createPersonWithCarPlan("p_tour", TollChoice.Toll)
      val plan: Plan = person.getSelectedPlan

      val changeModeForTour = new ChangeModeForTour(beamServices, allocator, beamScenario)
      val tours = org.matsim.core.router.TripStructureUtils.getSubtours(plan.getPlanElements)
      val subtour = tours.iterator().next()
      changeModeForTour.changeModeForTour(subtour, plan, BeamMode.WALK_TRANSIT)

      val legs = plan.getPlanElements.asScala.collect { case l: Leg => l }
      legs.foreach { leg =>
        TollChoice.fromLeg(leg) shouldBe None
      }
    }
  }
}
