package beam.utils.scenario

import beam.router.TollChoice

case class PersonId(id: String) extends AnyVal

case class HouseholdId(id: String) extends AnyVal

case class BlockId(id: Long) extends AnyVal

case class PersonInfo(
  personId: PersonId,
  householdId: HouseholdId,
  rank: Int,
  age: Int,
  excludedModes: Seq[String] = Seq.empty,
  rideHailServiceSubscription: Seq[String] = Seq.empty,
  isFemale: Boolean,
  valueOfTime: Double,
  wheelchairUser: Boolean = false,
  industry: Option[String]
)

object PlanElement {
  sealed trait PlanElementType

  object PlanElementType {

    def apply(planElementType: String): PlanElementType =
      planElementType match {
        case "activity" => Activity
        case "leg"      => Leg
      }
  }

  object Activity extends PlanElementType {
    override def toString: String = "activity"
  }

  object Leg extends PlanElementType {
    override def toString: String = "leg"
  }
}

case class PlanElement(
  tripId: String,
  tourId: String,
  personId: PersonId,
  planIndex: Int,
  planScore: Double,
  planSelected: Boolean,
  planElementType: PlanElement.PlanElementType,
  planElementIndex: Int,
  activityType: Option[String],
  activityLocationX: Option[Double],
  activityLocationY: Option[Double],
  activityEndTime: Option[Double],
  legMode: Option[String],
  legDepartureTime: Option[String],
  legTravelTime: Option[String],
  legExpectedTravelTime: Option[Double],
  legExpectedCost: Option[Double],
  legRouteType: Option[String],
  legRouteStartLink: Option[String],
  legRouteEndLink: Option[String],
  legRouteTravelTime: Option[Double],
  legRouteDistance: Option[Double],
  legRouteLinks: Seq[String],
  geoId: Option[String],
  tollChoice: Option[TollChoice] = None
)

case class HouseholdInfo(householdId: HouseholdId, cars: Int, income: Double, locationX: Double, locationY: Double)

case class VehicleInfo(vehicleId: String, vehicleTypeId: String, initialSoc: Option[Double], householdId: String)

case class BlockInfo(blockId: BlockId, x: Double, y: Double)
