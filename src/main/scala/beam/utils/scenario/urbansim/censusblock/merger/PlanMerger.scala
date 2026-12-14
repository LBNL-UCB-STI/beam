package beam.utils.scenario.urbansim.censusblock.merger

import beam.router.TollChoice
import beam.utils.scenario.urbansim.censusblock.entities.InputPlanElement
import beam.utils.scenario.{PersonId, PlanElement}

class PlanMerger(modeMap: Map[String, String], modeTollChoiceMap: Map[String, TollChoice] = Map.empty)
    extends Merger[InputPlanElement, PlanElement] {

  private val normalizedTollChoiceMap: Map[String, TollChoice] =
    modeTollChoiceMap.flatMap { case (k, v) =>
      Seq(k -> v, k.trim.toLowerCase -> v)
    }

  def merge(inputIterator: Iterator[InputPlanElement]): Iterator[PlanElement] = inputIterator.map(transform)

  private def transform(inputPlanElement: InputPlanElement): PlanElement = {
    val planIndex = inputPlanElement.planIndex.getOrElse(0)
    val resolvedTollChoice = inputPlanElement.tollChoice.orElse(
      inputPlanElement.tripMode.flatMap(rawMode => TollChoice.lookupMode(normalizedTollChoiceMap, rawMode))
    )
    PlanElement(
      inputPlanElement.tripId.getOrElse(""),
      inputPlanElement.tourId.getOrElse(""),
      PersonId(inputPlanElement.personId),
      planIndex,
      inputPlanElement.planScore.getOrElse(if (planIndex == 0) 0.0 else Double.NaN),
      planSelected = inputPlanElement.planSelected.getOrElse(planIndex == 0),
      PlanElement.PlanElementType(inputPlanElement.activityElement.toString),
      inputPlanElement.planElementIndex,
      inputPlanElement.ActivityType,
      inputPlanElement.x,
      inputPlanElement.y,
      inputPlanElement.departureTime,
      inputPlanElement.tripMode.map(convertMode),
      legDepartureTime = inputPlanElement.legDepartureTime,
      legTravelTime = inputPlanElement.legTravelTime,
      legExpectedTravelTime = inputPlanElement.expectedDurationMinutes,
      legExpectedCost = inputPlanElement.expectedCostDollars,
      legRouteType = None,
      legRouteStartLink = None,
      legRouteEndLink = None,
      legRouteTravelTime = None,
      legRouteDistance = None,
      legRouteLinks = Seq.empty,
      geoId = None,
      tollChoice = resolvedTollChoice
    )
  }

  private def convertMode(inputMode: String): String = modeMap.getOrElse(inputMode, inputMode)
}
