package beam.router

import beam.utils.BeamConfigUtils
import org.matsim.api.core.v01.population.{Leg, Plan}

/**
  * Represents a planned or requested auto toll choice (toll-free vs. toll-permitted)
  * used to align BEAM car routing and ActivitySim skim attribution.
  */
sealed trait TollChoice {
  def value: String
  def effectiveVot: Double
  def timeValueOfMoney: Double = 3600.0 / effectiveVot
}

object TollChoice {
  val FastestVot: Double = 10000000.0 // 1e7: matches ODRequester.dummyPersonAttributesFastest
  val AvoidTollVot: Double = 0.0001   // 1e-4: matches ODRequester.dummyPersonAttributesTollAvoid

  case object Free extends TollChoice {
    val value: String = "free"
    val effectiveVot: Double = AvoidTollVot
  }

  case object Toll extends TollChoice {
    val value: String = "toll"
    val effectiveVot: Double = FastestVot
  }

  val LegAttributeName: String = "toll_choice"

  def fromString(s: String): Option[TollChoice] = s.trim.toLowerCase match {
    case "free" => Some(Free)
    case "toll" => Some(Toll)
    case _      => None
  }

  def parseModeTollChoiceMap(entries: Option[List[String]]): Map[String, TollChoice] =
    entries.fold(Map.empty[String, TollChoice]) { list =>
      BeamConfigUtils.parseListToMap(list).flatMap { case (k, v) =>
        fromString(v).map(tc => k.trim.toLowerCase -> tc)
      }
    }

  def lookupMode(modeTollChoiceMap: Map[String, TollChoice], rawMode: String): Option[TollChoice] =
    if (modeTollChoiceMap.isEmpty) None
    else modeTollChoiceMap.get(rawMode).orElse(modeTollChoiceMap.get(rawMode.trim.toLowerCase))

  def plannedLegAt(matsimPlan: Plan, activityIndex: Int): Option[Leg] = {
    val legIdx = activityIndex * 2 + 1
    if (legIdx >= 0 && legIdx < matsimPlan.getPlanElements.size()) {
      matsimPlan.getPlanElements.get(legIdx) match {
        case leg: Leg => Some(leg)
        case _        => None
      }
    } else None
  }

  def fromLeg(leg: Leg): Option[TollChoice] =
    Option(leg.getAttributes.getAttribute(LegAttributeName)).map(_.toString).flatMap(fromString)

  def writeToLeg(leg: Leg, tollChoice: TollChoice): Unit =
    leg.getAttributes.putAttribute(LegAttributeName, tollChoice.value)

  def clearFromLeg(leg: Leg): Unit =
    leg.getAttributes.removeAttribute(LegAttributeName)
}
