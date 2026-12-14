package beam.agentsim.agents

import akka.actor.FSM.Failure
import akka.actor.{ActorRef, FSM, Props, Stash, Status}
import beam.agentsim.Resource._
import beam.agentsim.agents.BeamAgent._
import beam.agentsim.agents.PersonAgent._
import beam.agentsim.agents.choice.mode.TourModeChoiceMultinomialLogit
import beam.agentsim.agents.freight.FreightEntities.FREIGHT_ID_PREFIX
import beam.agentsim.agents.freight.input.FreightReader.{PAYLOAD_IDS, PAYLOAD_WEIGHT_IN_KG}
import beam.agentsim.agents.freight.PayloadPlan
import beam.agentsim.agents.household.HouseholdActor.ReleaseVehicle
import beam.agentsim.agents.household.HouseholdCAVDriverAgent
import beam.agentsim.agents.modalbehaviors.ChoosesMode.ChoosesModeData
import beam.agentsim.agents.modalbehaviors.DrivesVehicle._
import beam.agentsim.agents.modalbehaviors.{ChoosesMode, DrivesVehicle, ModeChoiceCalculator}
import beam.agentsim.agents.parking.ChoosesParking
import beam.agentsim.agents.parking.ChoosesParking.{ChoosingParkingSpot, ReleasingParkingSpot}
import beam.agentsim.agents.planning.BeamPlan.atHome
import beam.agentsim.agents.planning.Strategy.{TourModeChoiceStrategy, TripModeChoiceStrategy}
import beam.agentsim.agents.planning.{BeamPlan, Tour}
import beam.agentsim.agents.ridehail._
import beam.agentsim.agents.vehicles.AccessErrorCodes.UnknownInquiryIdError
import beam.agentsim.agents.vehicles.BeamVehicle.FuelConsumed
import beam.agentsim.agents.vehicles.EnergyEconomyAttributes.Powertrain
import beam.agentsim.agents.vehicles.VehicleCategory.Bike
import beam.agentsim.agents.vehicles._
import beam.agentsim.events.RideHailReservationConfirmationEvent.{Pooled, Solo}
import beam.agentsim.events._
import beam.agentsim.events.resources.{ReservationError, ReservationErrorCode}
import beam.agentsim.infrastructure.ChargingNetworkManager._
import beam.agentsim.infrastructure.ParkingNetworkManager._
import beam.agentsim.infrastructure.parking.ParkingMNL
import beam.agentsim.infrastructure.taz.{TAZ, TAZTreeMap}
import beam.agentsim.infrastructure.{ParkingInquiryResponse, ParkingStall}
import beam.agentsim.scheduler.BeamAgentScheduler.{CompletionNotice, IllegalTriggerGoToError, ScheduleTrigger}
import beam.agentsim.scheduler.Trigger.TriggerWithId
import beam.agentsim.scheduler.{BeamAgentSchedulerTimer, Trigger}
import beam.router.Modes.BeamMode
import beam.router.TourModes.BeamTourMode
import beam.router.Modes.BeamMode._
import beam.router.{RouteHistory, TollChoice}
import beam.router.model.{BeamLeg, EmbodiedBeamLeg, EmbodiedBeamTrip}
import beam.router.osm.TollCalculator
import beam.router.skim.{ActivitySimPathType, ActivitySimSkimmerEvent}
import beam.router.skim.event.{
  DriveTimeSkimmerEvent,
  ODSkimmerEvent,
  ODVehicleTypeSkimmerEvent,
  RideHailSkimmerEvent,
  UnmatchedRideHailRequestSkimmerEvent
}
import beam.sim.common.GeoUtils
import beam.sim.config.BeamConfig.Beam.Debug
import beam.sim.population.AttributesOfIndividual
import beam.sim.{BeamScenario, BeamServices, Geofence}
import beam.utils.DateUtils.getLastTransitTripTime
import beam.utils.MeasureUnitConversion._
import beam.utils.NetworkHelper
import beam.utils.logging.ExponentialLazyLogging
import com.conveyal.r5.transit.TransportNetwork
import org.matsim.api.core.v01.events.{
  ActivityEndEvent,
  ActivityStartEvent,
  PersonArrivalEvent,
  PersonEntersVehicleEvent,
  PersonLeavesVehicleEvent
}
import org.matsim.api.core.v01.population._
import org.matsim.api.core.v01.{Coord, Id}
import org.matsim.core.api.experimental.events.{EventsManager, TeleportationArrivalEvent}
import org.matsim.core.utils.misc.Time

import java.util.concurrent.atomic.AtomicReference
import scala.annotation.tailrec
import scala.concurrent.duration._
import scala.jdk.CollectionConverters.asScalaBufferConverter
import scala.util.Try
import scala.language.existentials

/**
  */
object PersonAgent {

  type VehicleStack = Vector[Id[BeamVehicle]]

  private[beam] def resolveActivitySimTollAttribution(
    enforceActivitySimTollChoice: Boolean,
    plannedLeg: Option[Leg],
    tripClassifier: BeamMode,
    tollInDollars: Double
  ): (Option[ActivitySimPathType], Double, Double) = {
    val tollInCents = tollInDollars * 100.0
    val maybeTollChoice =
      if (enforceActivitySimTollChoice && tripClassifier == BeamMode.CAR) {
        plannedLeg.filter(leg => BeamMode.isCar(leg.getMode)).flatMap(TollChoice.fromLeg)
      } else None

    maybeTollChoice match {
      case Some(TollChoice.Free) =>
        (Some(ActivitySimPathType.SOV), tollInCents, 0.0)
      case Some(TollChoice.Toll) =>
        (Some(ActivitySimPathType.SOVTOLL), 0.0, tollInCents)
      case None =>
        (None, tollInCents, 0.0)
    }
  }

  def props(
    scheduler: ActorRef,
    services: BeamServices,
    beamScenario: BeamScenario,
    modeChoiceCalculator: ModeChoiceCalculator,
    tourModeChoiceCalculator: TourModeChoiceMultinomialLogit,
    transportNetwork: TransportNetwork,
    tollCalculator: TollCalculator,
    router: ActorRef,
    rideHailManager: ActorRef,
    parkingManager: ActorRef,
    chargingNetworkManager: ActorRef,
    eventsManager: EventsManager,
    personId: Id[PersonAgent],
    householdRef: ActorRef,
    plan: Plan,
    fleetManagers: Seq[ActorRef],
    sharedVehicleFleets: Seq[ActorRef],
    possibleSharedVehicleTypes: Set[BeamVehicleType],
    routeHistory: RouteHistory
  ): Props = {
    Props(
      new PersonAgent(
        scheduler,
        services,
        beamScenario,
        modeChoiceCalculator,
        tourModeChoiceCalculator,
        transportNetwork,
        router,
        rideHailManager,
        eventsManager,
        personId,
        plan,
        parkingManager,
        chargingNetworkManager,
        tollCalculator,
        householdRef,
        fleetManagers,
        sharedVehicleFleets,
        possibleSharedVehicleTypes,
        routeHistory
      )
    )
  }

  sealed trait Traveling extends BeamAgentState

  trait PersonData extends DrivingData

  trait DrivingData {
    def currentVehicle: VehicleStack

    def passengerSchedule: PassengerSchedule

    def currentLegPassengerScheduleIndex: Int

    def withPassengerSchedule(newPassengerSchedule: PassengerSchedule): DrivingData

    def withCurrentLegPassengerScheduleIndex(currentLegPassengerScheduleIndex: Int): DrivingData

    def hasParkingBehaviors: Boolean

    def geofence: Option[Geofence]

    def legStartsAt: Option[Int]
  }

  case class LiterallyDrivingData(delegate: DrivingData, legEndsAt: Double, legStartsAt: Option[Int])
      extends DrivingData { // sorry
    def currentVehicle: VehicleStack = delegate.currentVehicle

    def passengerSchedule: PassengerSchedule = delegate.passengerSchedule

    def currentLegPassengerScheduleIndex: Int =
      delegate.currentLegPassengerScheduleIndex

    def withPassengerSchedule(newPassengerSchedule: PassengerSchedule): DrivingData =
      LiterallyDrivingData(delegate.withPassengerSchedule(newPassengerSchedule), legEndsAt, legStartsAt)

    def withCurrentLegPassengerScheduleIndex(currentLegPassengerScheduleIndex: Int): DrivingData =
      LiterallyDrivingData(
        delegate.withCurrentLegPassengerScheduleIndex(currentLegPassengerScheduleIndex),
        legEndsAt,
        legStartsAt
      )

    override def hasParkingBehaviors: Boolean = false

    override def geofence: Option[Geofence] = delegate.geofence
  }

  /**
    * holds information for agent enroute
    * @param isInEnrouteState flag to indicate whether agent is in enroute node
    * @param hasReservedFastChargerStall flag indicate if the agent has reserved a stall with fast charger point
    * @param stall2DestLegs car legs from enroute charging stall to original destination
    */
  case class EnrouteData(
    isInEnrouteState: Boolean = false,
    hasReservedFastChargerStall: Boolean = false,
    stall2DestLegs: Vector[EmbodiedBeamLeg] = Vector()
  ) {
    def isEnrouting: Boolean = isInEnrouteState && hasReservedFastChargerStall
  }

  case class BasePersonData(
    currentActivityIndex: Int = 0,
    currentTrip: Option[EmbodiedBeamTrip] = None,
    restOfCurrentTrip: List[EmbodiedBeamLeg] = List.empty,
    currentVehicle: VehicleStack = Vector.empty,
    currentTripMode: Option[BeamMode] = None,
    currentTourMode: Option[BeamTourMode] = None,
    currentTourPersonalVehicle: Option[Id[BeamVehicle]] = None,
    passengerSchedule: PassengerSchedule = PassengerSchedule(),
    currentLegPassengerScheduleIndex: Int = 0,
    hasDeparted: Boolean = false,
    currentTripCosts: Double = 0.0,
    rideHailReservedForLegs: IndexedSeq[EmbodiedBeamLeg] = IndexedSeq.empty,
    numberOfReplanningAttempts: Int = 0,
    failedTrips: IndexedSeq[EmbodiedBeamTrip] = IndexedSeq.empty,
    lastUsedParkingStall: Option[ParkingStall] = None,
    enrouteData: EnrouteData = EnrouteData(),
    deniedBoardingLegs: Set[EmbodiedBeamLeg] = Set.empty[EmbodiedBeamLeg]
  ) extends PersonData
      with ExponentialLazyLogging {

    def hasNextLeg: Boolean = restOfCurrentTrip.nonEmpty
    def nextLeg: EmbodiedBeamLeg = restOfCurrentTrip.head

    def accomplishedLegs: IndexedSeq[EmbodiedBeamLeg] = {
      val allLegs: IndexedSeq[EmbodiedBeamLeg] = currentTrip.map(_.legs).getOrElse(IndexedSeq.empty)
      val numberOfAccomplishedLegs = allLegs.size - restOfCurrentTrip.size
      allLegs.take(numberOfAccomplishedLegs)
    }

    def shouldReserveRideHail(): Boolean = {
      // if we are about to walk then ride-hail
      // OR we are at a ride-hail leg but we didn't reserve a RH yet
      hasNextLeg && nextLeg.asDriver && nextLeg.beamLeg.mode == WALK &&
      restOfCurrentTrip.tail.headOption.exists(_.isRideHail) ||
      restOfCurrentTrip.headOption.exists(_.isRideHail) && !rideHailReservedForLegs.contains(restOfCurrentTrip.head)
    }

    def currentTripModeIsIn(modes: BeamMode*): Boolean = currentTripMode.exists(modes.contains)

    override def withPassengerSchedule(newPassengerSchedule: PassengerSchedule): DrivingData =
      copy(passengerSchedule = newPassengerSchedule)

    override def withCurrentLegPassengerScheduleIndex(
      newLegPassengerScheduleIndex: Int
    ): DrivingData = copy(currentLegPassengerScheduleIndex = newLegPassengerScheduleIndex)

    override def hasParkingBehaviors: Boolean = true

    override def geofence: Option[Geofence] = None
    override def legStartsAt: Option[Int] = None
  }

  case class ActivityStartTrigger(tick: Int) extends Trigger

  case class ActivityEndTrigger(tick: Int) extends Trigger

  case class PersonDepartureTrigger(tick: Int) extends Trigger

  case class TeleportationEndsTrigger(tick: Int) extends Trigger

  case object PerformingActivity extends BeamAgentState

  case object ChoosingMode extends Traveling

  case object Teleporting extends Traveling

  case object WaitingForDeparture extends Traveling

  case object WaitingForReservationConfirmation extends Traveling

  case object WaitingForRideHailReservationConfirmation extends Traveling

  case object Waiting extends Traveling

  case object ProcessingNextLegOrStartActivity extends Traveling

  case object ActuallyProcessingNextLegOrStartActivity extends Traveling

  case object TryingToBoardVehicle extends Traveling

  case object WaitingToDrive extends Traveling

  case object WaitingToDriveInterrupted extends Traveling

  case object PassengerScheduleEmpty extends Traveling

  case object PassengerScheduleEmptyInterrupted extends Traveling

  case object ReadyToChooseParking extends Traveling

  case object Moving extends Traveling

  case object Driving extends Traveling

  case object DrivingInterrupted extends Traveling

  case object EnrouteRefueling extends Traveling

  def correctTripEndTime(
    trip: EmbodiedBeamTrip,
    endTime: Int,
    bodyVehicleId: Id[BeamVehicle],
    bodyVehicleTypeId: Id[BeamVehicleType]
  ): EmbodiedBeamTrip = {
    if (trip.tripClassifier != WALK && trip.tripClassifier != WALK_TRANSIT) {
      trip.copy(
        legs = trip.legs
          .dropRight(1) :+ EmbodiedBeamLeg
          .dummyLegAt(
            endTime - trip.legs.last.beamLeg.duration,
            bodyVehicleId,
            isLastLeg = true,
            trip.legs.dropRight(1).last.beamLeg.travelPath.endPoint.loc,
            WALK,
            bodyVehicleTypeId,
            asDriver = true,
            trip.legs.last.beamLeg.duration
          )
      )
    } else {
      trip
    }
  }

  def findPersonData(data: DrivingData): Option[BasePersonData] = data match {
    case basePersonData: BasePersonData => Some(basePersonData)
    case _                              => None
  }
}

class PersonAgent(
  val scheduler: ActorRef,
  val beamServices: BeamServices,
  val beamScenario: BeamScenario,
  val modeChoiceCalculator: ModeChoiceCalculator,
  val tourModeChoiceCalculator: TourModeChoiceMultinomialLogit,
  val transportNetwork: TransportNetwork,
  val router: ActorRef,
  val rideHailManager: ActorRef,
  val eventsManager: EventsManager,
  override val id: Id[PersonAgent],
  val matsimPlan: Plan,
  val parkingManager: ActorRef,
  val chargingNetworkManager: ActorRef,
  val tollCalculator: TollCalculator,
  val householdRef: ActorRef,
  val fleetManagers: Seq[ActorRef] = Vector(),
  val sharedVehicleFleets: Seq[ActorRef] = Vector(),
  val possibleSharedVehicleTypes: Set[BeamVehicleType] = Set.empty,
  val routeHistory: RouteHistory
) extends DrivesVehicle[PersonData]
    with ChoosesMode
    with ChoosesParking
    with Stash
    with ExponentialLazyLogging {

  override val eventBuilderActor: ActorRef = beamServices.eventBuilderActor
  implicit val debug: Debug = beamServices.beamConfig.beam.debug

  val networkHelper: NetworkHelper = beamServices.networkHelper
  val geo: GeoUtils = beamServices.geo

  val minDistanceToTrainStop: Double =
    beamScenario.beamConfig.beam.agentsim.agents.tripBehaviors.carUsage.minDistanceToTrainStop

  val bodyType: BeamVehicleType = beamScenario.vehicleTypes(
    Id.create(beamScenario.beamConfig.beam.agentsim.agents.bodyType, classOf[BeamVehicleType])
  )

  val body: BeamVehicle = new BeamVehicle(
    BeamVehicle.createId(id, Some("body")),
    new Powertrain(bodyType.primaryFuelConsumptionInJoulePerMeter),
    bodyType,
    vehicleManagerId = new AtomicReference(VehicleManager.NoManager.managerId)
  )

  body.setManager(Some(self))
  beamVehicles.put(body.id, ActualVehicle(body))

  val vehicleFleets: Seq[ActorRef] = fleetManagers ++ sharedVehicleFleets

  val attributes: AttributesOfIndividual =
    matsimPlan.getPerson.getCustomAttributes
      .get("beam-attributes")
      .asInstanceOf[AttributesOfIndividual]

  val _experiencedBeamPlan: BeamPlan = BeamPlan(matsimPlan)

  private var totFuelConsumed: FuelConsumed = FuelConsumed(0.0, 0.0)
  private var curFuelConsumed: FuelConsumed = FuelConsumed(0.0, 0.0)

  override def payloadDataForLeg(
    beamLeg: BeamLeg,
    drivingData: DrivingData
  ): Option[(IndexedSeq[Id[PayloadPlan]], Double)] = drivingData match {
    case data: BasePersonData if beamLeg.mode == BeamMode.CAR =>
      getPayloadDataFromPlan(data.currentActivityIndex)
    case _ => None
  }

  def wheelchairUser: Boolean = {
    attributes.wheelchairUser
  }

  private def updateFuelConsumed(fuelOption: Option[FuelConsumed]): Unit = {
    val newFuelConsumed = fuelOption.getOrElse(FuelConsumed(0.0, 0.0))
    curFuelConsumed = FuelConsumed(
      curFuelConsumed.primaryFuel + newFuelConsumed.primaryFuel,
      curFuelConsumed.secondaryFuel + newFuelConsumed.secondaryFuel
    )
    totFuelConsumed = FuelConsumed(
      totFuelConsumed.primaryFuel + curFuelConsumed.primaryFuel,
      totFuelConsumed.secondaryFuel + curFuelConsumed.secondaryFuel
    )
  }

  private def resetFuelConsumed(): Unit = curFuelConsumed = FuelConsumed(0.0, 0.0)

  override def logDepth: Int = beamScenario.beamConfig.beam.debug.actor.logDepth

  val lastTickOfSimulation: Int = Time
    .parseTime(beamScenario.beamConfig.beam.agentsim.endTime)
    .toInt - beamServices.beamConfig.beam.agentsim.schedulerParallelismWindow

  /**
    * identifies agents with remaining range which is smaller than their remaining tour
    *
    * @param personData current state data cast as a [[BasePersonData]]
    * @return true if they have enough fuel, or fuel type is not exhaustible
    */
  def calculateRemainingTripData(personData: BasePersonData): Option[ParkingMNL.RemainingTripData] = {

    // if enroute then trip is not started yet, pick vehicle id of next leg (head of rest of the trip)
    // else the vehicle information is available in `currentVehicle`
    val vehicleId =
      if (personData.enrouteData.isInEnrouteState) personData.restOfCurrentTrip.head.beamVehicleId
      else personData.currentVehicle.head

    val beamVehicle = beamVehicles(vehicleId).vehicle

    val refuelNeeded: Boolean =
      beamVehicle.isRefuelNeeded(
        beamScenario.beamConfig.beam.agentsim.agents.rideHail.human.refuelRequiredThresholdInMeters,
        beamScenario.beamConfig.beam.agentsim.agents.rideHail.human.noRefuelThresholdInMeters
      )

    if (refuelNeeded) {

      val primaryFuelLevelInJoules: Double = beamScenario
        .privateVehicles(vehicleId)
        .primaryFuelLevelInJoules

      val primaryFuelConsumptionInJoulePerMeter: Double =
        beamVehicle.beamVehicleType.primaryFuelConsumptionInJoulePerMeter

      val remainingTourDist: Double = nextActivity(personData) match {
        case Some(nextAct) =>
          // in the case that we are headed "home", we need to motivate charging.
          // in order to induce range anxiety, we need to have agents consider
          // their tomorrow activities. the agent's first leg of the day
          // is used here to add distance to a "ghost activity" tomorrow morning
          // which is used in place of our real remaining tour distance of 0.0
          // which should help encourage residential end-of-day charging
          val tomorrowFirstLegDistance =
            if (atHome(nextAct)) {
              findFirstCarLegOfTrip(personData) match {
                case Some(carLeg) =>
                  carLeg.beamLeg.travelPath.distanceInM
                case None =>
                  0.0
              }
            } else 0.0

          val tripIndexOfElement = currentTour(personData)
            .tripIndexOfElement(nextAct)
            .getOrElse(throw new IllegalArgumentException(s"Element [$nextAct] not found"))
          val nextActIdx = tripIndexOfElement - 1
          currentTour(personData).trips
            .slice(nextActIdx, currentTour(personData).trips.length)
            .sliding(2, 1)
            .toList
            .foldLeft(tomorrowFirstLegDistance) { (sum, pair) =>
              sum + Math
                .ceil(
                  beamServices.skims.od_skimmer
                    .getTimeDistanceAndCost(
                      pair.head.activity.getCoord,
                      pair.last.activity.getCoord,
                      0,
                      CAR,
                      beamVehicle.beamVehicleType.id,
                      beamVehicle.beamVehicleType,
                      beamServices.beamScenario.fuelTypePrices(beamVehicle.beamVehicleType.primaryFuelType)
                    )
                    .distance
                )
            }

        case None =>
          0.0
      }

      Some(
        ParkingMNL.RemainingTripData(
          primaryFuelLevelInJoules,
          primaryFuelConsumptionInJoulePerMeter,
          remainingTourDist,
          beamScenario.beamConfig.beam.agentsim.agents.parking.rangeAnxietyBuffer
        )
      )

    } else {
      None
    }
  }

  startWith(Uninitialized, BasePersonData())

  def currentTour(data: BasePersonData): Tour = {
    stateName match {
      case PerformingActivity =>
        _experiencedBeamPlan.getTourContaining(currentActivity(data))
      case _ =>
        _experiencedBeamPlan.getTourContaining(nextActivity(data).get)
    }
  }

  def isFirstTripWithinTour(nextAct: Activity): Boolean = {
    val (tripIndexOfElement: Int, _) = currentTripIndexWithinTour(nextAct)
    tripIndexOfElement == 0
  }

  def isLastTripWithinTour(nextAct: Activity): Boolean = {
    val (tripIndexOfElement: Int, lastTripIndex: Int) = currentTripIndexWithinTour(nextAct)
    tripIndexOfElement == lastTripIndex
  }

  def isFirstOrLastTripWithinTour(nextAct: Activity): Boolean = {
    val (tripIndexOfElement: Int, lastTripIndex: Int) = currentTripIndexWithinTour(nextAct)
    tripIndexOfElement == 0 || tripIndexOfElement == lastTripIndex
  }

  def currentTripIndexWithinTour(nextAct: Activity): (Int, Int) = {
    val tour = _experiencedBeamPlan.getTourContaining(nextAct)
    val lastTripIndex = tour.trips.size - 1
    val tripIndexOfElement = tour
      .tripIndexOfElement(nextAct)
      .getOrElse(throw new IllegalArgumentException(s"Element [$nextAct] not found"))
    (tripIndexOfElement, lastTripIndex)
  }

  def currentActivity(data: BasePersonData): Activity =
    _experiencedBeamPlan.activities(data.currentActivityIndex)

  def nextActivity(data: BasePersonData): Option[Activity] = {
    val ind = data.currentActivityIndex + 1
    if (ind < 0 || ind >= _experiencedBeamPlan.activities.length) {
      None
    } else {
      Some(_experiencedBeamPlan.activities(ind))
    }
  }

  private def findFirstCarLegOfTrip(data: BasePersonData): Option[EmbodiedBeamLeg] = {
    @tailrec
    def _find(remaining: IndexedSeq[EmbodiedBeamLeg]): Option[EmbodiedBeamLeg] = {
      if (remaining.isEmpty) None
      else if (remaining.head.beamLeg.mode == CAR) Some { remaining.head }
      else _find(remaining.tail)
    }
    for {
      trip <- data.currentTrip
      leg  <- _find(trip.legs)
    } yield {
      leg
    }
  }

  def calculateActivityEndTime(activity: Activity, tick: Double): Double = {
    def activityEndTime: Double = {
      def fallbackActivityEndTime: Double = {
        // logWarn(s"Activity endTime is negative or infinite ${activity}, assuming duration of 10 minutes.")
        // TODO consider ending the day here to match MATSim convention for start/end activity
        tick + 60 * 10
      }
      val endTime = activity.getEndTime
      var returnVal: Double =
        fallbackActivityEndTime //Because OptionalTime doesn't have a method which returns - given an fn
      endTime.ifDefined(endTimeVal =>
        if (endTimeVal >= tick) returnVal = endTimeVal
        else if (endTimeVal >= 0.0 && endTimeVal < tick) returnVal = tick
      )
      returnVal
    }

    val endTime: Double = beamServices.beamScenario.fixedActivitiesDurations.get(activity.getType) match {
      case Some(fixedDuration) => tick + fixedDuration
      case _                   => activityEndTime
    }
    if (lastTickOfSimulation >= tick) {
      Math.min(lastTickOfSimulation, endTime)
    } else {
      endTime
    }
  }

  private def endActivityAndDepart(
    tick: Double,
    currentTrip: EmbodiedBeamTrip,
    data: BasePersonData
  ): Unit = {
    assert(currentActivity(data).getLinkId != null)

    def convertToJavaList(value: Any): java.util.List[String] = {
      import scala.jdk.CollectionConverters._
      value match {
        case v: scala.collection.immutable.Vector[_] => v.map(_.toString).asJava
        case v: java.util.Vector[_]                  => new java.util.ArrayList(v.asInstanceOf[java.util.Vector[String]])
        case v: java.util.List[_]                    => v.asInstanceOf[java.util.List[String]]
        case v: scala.collection.Seq[_]              => v.map(_.toString).asJava
        case v: String                               => parsePayloadIdsString(v).asJava
        case _                                       => java.util.Collections.emptyList[String]()
      }
    }

    val (tripId, payloadWeightInKg, payloadIds): (String, String, java.util.List[String]) =
      _experiencedBeamPlan.trips.lift(data.currentActivityIndex + 1) match {
        case Some(trip) =>
          trip.leg
            .map(l =>
              (
                Option(l.getAttributes.getAttribute("trip_id")).map(_.toString).getOrElse(""),
                Option(l.getAttributes.getAttribute("PayloadWeightInKg")).map(_.toString).getOrElse(""),
                Option(l.getAttributes.getAttribute("PayloadIds"))
                  .map(convertToJavaList)
                  .getOrElse(java.util.Collections.emptyList[String]())
              )
            )
            .getOrElse(("", "", java.util.Collections.emptyList[String]()))
        case None => ("", "", java.util.Collections.emptyList[String]())
      }

    eventsManager.processEvent(
      new ActivityEndEvent(
        tick,
        id,
        currentActivity(data).getLinkId,
        currentActivity(data).getFacilityId,
        currentActivity(data).getType
      )
    )
    val pde = new BeamPersonDepartureEvent(
      tick,
      id,
      currentActivity(data).getLinkId,
      currentTrip.tripClassifier.value,
      tripId,
      payloadIds,
      payloadWeightInKg
    )
    eventsManager.processEvent(pde)
  }

  when(Uninitialized) { case Event(TriggerWithId(InitializeTrigger(_), triggerId), _) =>
    goto(Initialized) replying CompletionNotice(
      triggerId,
      Vector(ScheduleTrigger(ActivityStartTrigger(0), self))
    )
  }

  when(Initialized) { case Event(TriggerWithId(ActivityStartTrigger(tick), triggerId), data: BasePersonData) =>
    logDebug(s"starting at ${currentActivity(data).getType} @ $tick")
    goto(PerformingActivity) replying CompletionNotice(
      triggerId,
      Vector(
        ScheduleTrigger(
          ActivityEndTrigger(currentActivity(data).getEndTime.orElse(beam.UNDEFINED_TIME).toInt),
          self
        )
      )
    )
  }

  when(PerformingActivity) { case Event(TriggerWithId(ActivityEndTrigger(tick), triggerId), data: BasePersonData) =>
    nextActivity(data) match {
      case None =>
        logger.debug(s"didn't get nextActivity, PersonAgent:$id")
        stay replying CompletionNotice(triggerId)
      case Some(nextAct) =>
        logDebug(s"wants to go to ${nextAct.getType} @ $tick")
        holdTickAndTriggerId(tick, triggerId)
        val modeOfNextLeg = _experiencedBeamPlan.getTripStrategy[TripModeChoiceStrategy](nextAct).mode
        val currentTour = _experiencedBeamPlan.getTourContaining(nextAct)
        val currentTourModeChoiceStrategy = _experiencedBeamPlan.getTourStrategy[TourModeChoiceStrategy](nextAct)
        val sanitizedCurrentTourModeChoiceStrategy =
          currentTourModeChoiceStrategy.tourVehicle match {
            case Some(vehicleId)
                if BeamVehicle.isEmergencyVehicle(vehicleId) &&
                  !beamVehicles.contains(vehicleId) =>
              logger.debug(
                s"Person ${this.id}: Clearing stale emergency tour vehicle $vehicleId before ChoosingMode"
              )
              val updatedStrategy = TourModeChoiceStrategy(currentTourModeChoiceStrategy.tourMode, None)
              _experiencedBeamPlan.putStrategy(currentTour, updatedStrategy)
              updatedStrategy
            case _ =>
              currentTourModeChoiceStrategy
          }
        val currentCoord = currentActivity(data).getCoord
        val nextCoord = nextActivity(data).get.getCoord

        val parentTourStrategy: Option[TourModeChoiceStrategy] = getParentTourStrategy(currentTour)
        val onSubtour: Boolean = parentTourStrategy.isDefined
        val effectiveParentTourVehicleId: Option[Id[BeamVehicle]] =
          ChoosesMode.effectiveParentTourVehicle(parentTourStrategy)

        val (resolvedSubtourVehicle: Option[Id[BeamVehicle]], effectiveTourStrategy: TourModeChoiceStrategy) =
          if (onSubtour) {
            // A subtour only inherits a vehicle if the enclosing parent tour is explicitly CAR_BASED or BIKE_BASED.
            // Walk-based parent tours (e.g. WALK_TRANSIT with egress car at station) must NOT pass that vehicle to a workplace subtour.
            val parentTourHasVehicle = parentTourStrategy.exists(s =>
              s.tourMode.contains(BeamTourMode.CAR_BASED) || s.tourMode.contains(BeamTourMode.BIKE_BASED)
            )
            val parentVehicleMissing = effectiveParentTourVehicleId.forall(v => !beamVehicles.contains(v))
            val subtourVehicle: Option[Id[BeamVehicle]] =
              if (parentTourHasVehicle) {
                val adoptedParentVehicle =
                  if (parentVehicleMissing) {
                    // If the parent vehicle was lost or replaced (e.g. by an emergency vehicle), adopt the matching vehicle
                    // currently held in personData or active in beamVehicles so parent and subtour remain synchronized.
                    data.currentTourPersonalVehicle
                      .filter(vId =>
                        beamVehicles.get(vId).exists { v =>
                          ChoosesMode.vehicleMatchesTourMode(
                            parentTourStrategy.get.tourMode,
                            v.vehicle.beamVehicleType.vehicleCategory
                          )
                        }
                      )
                      .orElse {
                        beamVehicles.values.collectFirst {
                          case ActualVehicle(v)
                              if ChoosesMode.vehicleMatchesTourMode(
                                parentTourStrategy.get.tourMode,
                                v.beamVehicleType.vehicleCategory
                              ) =>
                            v.id
                        }
                      }
                  } else {
                    effectiveParentTourVehicleId
                  }

                if (parentVehicleMissing && adoptedParentVehicle.isDefined) {
                  parentTourStrategy.foreach { pStrat =>
                    updateParentTourStrategy(currentTour, pStrat.copy(tourVehicle = adoptedParentVehicle))
                  }
                }
                adoptedParentVehicle
              } else {
                // When parent tour is walk-based, keep the subtour's own vehicle if it is allowed (e.g. an emergency car)
                ChoosesMode.sanitizeTourVehicleId(
                  sanitizedCurrentTourModeChoiceStrategy.tourVehicle,
                  parentTourVehicleId = None,
                  onSubTour = true
                )
              }

            val cleanedSubtourStrategy =
              TourModeChoiceStrategy(sanitizedCurrentTourModeChoiceStrategy.tourMode, subtourVehicle)
            _experiencedBeamPlan.putStrategy(currentTour, cleanedSubtourStrategy)
            (subtourVehicle, cleanedSubtourStrategy)
          } else {
            (effectiveParentTourVehicleId, sanitizedCurrentTourModeChoiceStrategy)
          }

        val resolvedTourPersonalVehicle = if (onSubtour) {
          resolvedSubtourVehicle
        } else {
          data.currentTourPersonalVehicle.orElse(effectiveTourStrategy.tourVehicle)
        }

        goto(ChoosingMode) using ChoosesModeData.validated(
          personData = data.copy(
            // We current tour mode is defined in _experiencedBeamPlan.getTourStrategy
            // If we have the currentTourPersonalVehicle then we should use it
            // use the mode of the next leg as the new trip mode.
            currentTripMode = modeOfNextLeg,
            currentTourMode = effectiveTourStrategy.tourMode,
            // Prefer the currently carried vehicle over the current tour strategy. During replanning, the
            // current tour strategy may be cleared while the person still needs to hold onto a parent-tour
            // vehicle that remains physically available.
            currentTourPersonalVehicle = resolvedTourPersonalVehicle,
            passengerSchedule = PassengerSchedule(),
            numberOfReplanningAttempts = 0,
            failedTrips = IndexedSeq.empty,
            enrouteData = EnrouteData(),
            deniedBoardingLegs = Set.empty[EmbodiedBeamLeg]
          ),
          currentLocation = SpaceTime(currentCoord, _currentTick.get),
          allAvailableStreetVehicles = beamVehicles.values.toVector,
          excludeModes =
            if (canUseCars(currentCoord, nextCoord)) Set.empty
            else Set(BeamMode.RIDE_HAIL, BeamMode.CAR, BeamMode.CAV)
        )(agent = this, context = "ActivityEndTrigger -> ChoosingMode transition")
    }
  }

  when(Teleporting) {
    case Event(
          TriggerWithId(PersonDepartureTrigger(tick), triggerId),
          data: BasePersonData
        ) if data.currentTrip.isDefined && !data.hasDeparted =>
      endActivityAndDepart(tick, data.currentTrip.get, data)

      val arrivalTime = tick + data.currentTrip.get.totalTravelTimeInSecs
      scheduler ! CompletionNotice(
        triggerId,
        Vector(ScheduleTrigger(TeleportationEndsTrigger(arrivalTime), self))
      )

      stay() using data.copy(hasDeparted = true)

    case Event(
          TriggerWithId(TeleportationEndsTrigger(tick), triggerId),
          data: BasePersonData
        ) if data.currentTrip.isDefined && data.hasDeparted =>
      holdTickAndTriggerId(tick, triggerId)

      val currentTrip = data.currentTrip.get
      val teleportationEvent = new TeleportationEvent(
        time = tick,
        person = id,
        departureTime = currentTrip.legs.head.beamLeg.startTime,
        arrivalTime = tick,
        startX = currentTrip.legs.head.beamLeg.travelPath.startPoint.loc.getX,
        startY = currentTrip.legs.head.beamLeg.travelPath.startPoint.loc.getY,
        endX = currentTrip.legs.last.beamLeg.travelPath.endPoint.loc.getX,
        endY = currentTrip.legs.last.beamLeg.travelPath.endPoint.loc.getY,
        currentTripMode = data.currentTripMode.map(_.value)
      )
      eventsManager.processEvent(teleportationEvent)

      goto(ProcessingNextLegOrStartActivity) using data.copy(
        currentVehicle = Vector.empty[Id[BeamVehicle]],
        hasDeparted = true
      )

  }

  when(WaitingForDeparture) {

    /**
      * Callback from [[ChoosesMode]]
      */
    case Event(
          TriggerWithId(PersonDepartureTrigger(tick), triggerId),
          data: BasePersonData
        ) if data.currentTrip.isDefined && !data.hasDeparted =>
      endActivityAndDepart(tick, data.currentTrip.get, data)

      holdTickAndTriggerId(tick, triggerId)
      goto(ProcessingNextLegOrStartActivity) using data.copy(hasDeparted = true)

    case Event(
          TriggerWithId(PersonDepartureTrigger(tick), triggerId),
          data: BasePersonData
        ) if data.hasDeparted =>
      // We're coming back from replanning, i.e. we are already on the trip, so we don't throw a departure event
      logDebug(s"replanned to leg ${data.restOfCurrentTrip.head}")
      holdTickAndTriggerId(tick, triggerId)
      goto(ProcessingNextLegOrStartActivity)
  }

  def validateTourVehicleConsistency(
    newPersonData: BasePersonData,
    availableVehicles: Vector[VehicleOrToken],
    context: String
  ): Unit = {
    val availableVehicleIds = availableVehicles.map(_.id).toSet
    // Check current tour strategy
    val currentTourStrategy = getCurrentTourStrategy(newPersonData)
    val parentTourStrategy = getParentTourStrategy(newPersonData)
    currentTourStrategy.tourVehicle match {
      case Some(currentTourVehicle) =>
        if (!availableVehicleIds.contains(currentTourVehicle)) {
          logger.warn(
            s"Person ${this.id}: Current tour strategy references vehicle $currentTourVehicle " +
            s"in $context, but it's not available. Available vehicles: ${availableVehicleIds.mkString(", ")}"
          )
          logTourVehicleDiagnostics(
            newPersonData,
            availableVehicles,
            context,
            s"current-tour-strategy vehicle $currentTourVehicle missing from available vehicle set"
          )
        }
        // Also check if personData is being reset to None while strategy has vehicle
        if (newPersonData.currentTourPersonalVehicle.isEmpty) {
          logger.warn(
            s"Person ${this.id}: currentTourPersonalVehicle reset to None in $context, " +
            s"but current tour strategy still references vehicle $currentTourVehicle. " +
            s"currentTourStrategy=$currentTourStrategy, parentTourStrategy=$parentTourStrategy, " +
            s"availableVehicles=${availableVehicleIds.mkString(", ")}, personData=$newPersonData"
          )
          logTourVehicleDiagnostics(
            newPersonData,
            availableVehicles,
            context,
            s"current-tour-strategy vehicle $currentTourVehicle set while personData currentTourPersonalVehicle is empty"
          )
        }
      case None => // No current tour vehicle, that's fine
    }

    // Check parent tour strategy (only relevant when parent tour is vehicle-based; walk-based parents do not pass vehicles to subtours)
    val parentTourHasVehicle = parentTourStrategy.exists(s =>
      s.tourMode.contains(BeamTourMode.CAR_BASED) || s.tourMode.contains(BeamTourMode.BIKE_BASED)
    )
    val effectiveParentTourVehicle = if (parentTourHasVehicle) parentTourStrategy.flatMap(_.tourVehicle) else None
    effectiveParentTourVehicle match {
      case Some(parentTourVehicle) if currentTourStrategy.tourMode.exists(_.isVehicleBased) =>
        if (!availableVehicleIds.contains(parentTourVehicle)) {
          logger.warn(
            s"Person ${this.id}: Parent tour strategy references vehicle $parentTourVehicle " +
            s"in $context, but it's not available. Available vehicles: ${availableVehicleIds.mkString(", ")}"
          )
          logTourVehicleDiagnostics(
            newPersonData,
            availableVehicles,
            context,
            s"parent-tour-strategy vehicle $parentTourVehicle missing from available vehicle set"
          )
        }
        // Also check if personData is being reset to None while parent strategy has vehicle
        if (newPersonData.currentTourPersonalVehicle.isEmpty) {
          logger.warn(
            s"Person ${this.id}: currentTourPersonalVehicle reset to None in $context, " +
            s"but parent tour strategy still references vehicle $parentTourVehicle. " +
            s"currentTourStrategy=$currentTourStrategy, parentTourStrategy=$parentTourStrategy, " +
            s"availableVehicles=${availableVehicleIds.mkString(", ")}, personData=$newPersonData"
          )
          logTourVehicleDiagnostics(
            newPersonData,
            availableVehicles,
            context,
            s"parent-tour-strategy vehicle $parentTourVehicle set while personData currentTourPersonalVehicle is empty"
          )
        }
      case Some(parentTourVehicle) =>
        logger.debug(
          s"Person ${this.id}: Parent tour vehicle $parentTourVehicle not available, " +
          s"but current tour is non-vehicle-based, so this is expected"
        )
      case _ => // No parent tour vehicle, that's fine
    }
  }

  protected def logTourVehicleDiagnostics(
    data: BasePersonData,
    availableVehicles: Vector[VehicleOrToken],
    context: String,
    reason: String
  ): Unit = {
    def formatCoord(coord: Coord): String =
      if (coord == null) "null" else f"(${coord.getX}%.1f,${coord.getY}%.1f)"

    def formatActivity(activity: Activity): String =
      s"${activity.getType}@${formatCoord(activity.getCoord)} link=${Option(activity.getLinkId).map(_.toString).getOrElse("null")}"

    def formatLeg(leg: Leg): String = {
      val attrs = leg.getAttributes
      val tourId = Option(attrs.getAttribute("tour_id")).getOrElse("null")
      val tourMode = Option(attrs.getAttribute("tour_mode")).getOrElse("null")
      val tourVehicle = Option(attrs.getAttribute("tour_vehicle")).getOrElse("null")
      s"mode=${leg.getMode},tourId=$tourId,tourMode=$tourMode,tourVehicle=$tourVehicle"
    }

    def formatTour(tour: Tour): String = {
      val strategy = _experiencedBeamPlan.getStrategy[TourModeChoiceStrategy](tour)
      val acts = tour.activities.map(_.getType).mkString("->")
      val origin = tour.originActivity.map(_.getType).getOrElse("none")
      s"id=${tour.tourId},origin=$origin,activities=$acts,strategy=$strategy"
    }

    val currentActOpt = Try(currentActivity(data)).toOption
    val nextActOpt = nextActivity(data)
    val currentTourOpt = Try(currentTour(data)).toOption
    val currentTourStrategyOpt = Try(getCurrentTourStrategy(data)).toOption
    val parentTourOpt =
      currentTourOpt.flatMap(_.originActivity.flatMap(act => Try(_experiencedBeamPlan.getTourContaining(act)).toOption))
    val parentTourStrategyOpt = Try(getParentTourStrategy(data)).toOption.flatten
    val nextTripLegOpt =
      nextActOpt.flatMap(act => Try(_experiencedBeamPlan.getTripContaining(act).leg).toOption.flatten)
    val availableVehicleIds = availableVehicles.map(_.id).mkString(", ")
    val beamVehicleIds = beamVehicles.keys.map(_.toString).toVector.sorted.mkString(", ")
    val allTours = _experiencedBeamPlan.tours.map(formatTour).mkString(" || ")
    val tripStrategyOpt = nextActOpt.map(act => _experiencedBeamPlan.getTripStrategy[TripModeChoiceStrategy](act))

    logger.debug(
      s"Person ${this.id}: Tour vehicle diagnostics [$reason] in $context. " +
      s"state=$stateName, tick=${_currentTick.getOrElse(-1)}, currentActivityIndex=${data.currentActivityIndex}, " +
      s"currentActivity=${currentActOpt.map(formatActivity).getOrElse("none")}, " +
      s"nextActivity=${nextActOpt.map(formatActivity).getOrElse("none")}, " +
      s"personData(currentTripMode=${data.currentTripMode}, currentTourMode=${data.currentTourMode}, " +
      s"currentTourPersonalVehicle=${data.currentTourPersonalVehicle}, hasDeparted=${data.hasDeparted}, " +
      s"numberOfReplanningAttempts=${data.numberOfReplanningAttempts}), " +
      s"tripStrategy=${tripStrategyOpt.getOrElse("none")}, currentTour=${currentTourOpt.map(formatTour).getOrElse("none")}, " +
      s"currentTourStrategy=${currentTourStrategyOpt
        .getOrElse("none")}, parentTour=${parentTourOpt.map(formatTour).getOrElse("none")}, " +
      s"parentTourStrategy=${parentTourStrategyOpt
        .getOrElse("none")}, nextTripLeg=${nextTripLegOpt.map(formatLeg).getOrElse("none")}, " +
      s"availableVehicleIds=[$availableVehicleIds], beamVehicleIds=[$beamVehicleIds], allTours=[$allTours]"
    )
  }

  private def canUseCars(currentCoord: Coord, nextCoord: Coord): Boolean = {
    currentCoord == null || beamScenario.trainStopQuadTree
      .getDisk(currentCoord.getX, currentCoord.getY, minDistanceToTrainStop)
      .isEmpty || beamScenario.trainStopQuadTree.getDisk(nextCoord.getX, nextCoord.getY, minDistanceToTrainStop).isEmpty
  }

  private def handleFailedRideHailReservation(
    error: ReservationError,
    response: RideHailResponse,
    data: BasePersonData
  ): State = {
    logDebug(s"replanning because ${error.errorCode}")
    val tick = _currentTick.getOrElse(response.request.departAt)
    val replanningReason = getReplanningReasonFrom(data, error.errorCode.entryName)
    eventsManager.processEvent(
      new RideHailReservationConfirmationEvent(
        tick,
        Id.createPersonId(id),
        None,
        RideHailReservationConfirmationEvent.typeWhenPooledIs(response.request.asPooled),
        Some(error.errorCode),
        response.request.requestTime,
        response.request.departAt,
        response.request.quotedWaitTime,
        beamServices.geo.utm2Wgs(response.request.pickUpLocationUTM),
        beamServices.geo.utm2Wgs(response.request.destinationUTM),
        None,
        response.directTripTravelProposal.map(_.travelDistanceForCustomer(bodyVehiclePersonId)),
        response.directTripTravelProposal.map(proposal =>
          proposal.travelTimeForCustomer(bodyVehiclePersonId) + proposal.timeToCustomer(bodyVehiclePersonId)
        ),
        None,
        response.request.withWheelchair
      )
    )
    eventsManager.processEvent(
      new UnmatchedRideHailRequestSkimmerEvent(
        eventTime = tick,
        tazId = beamScenario.tazTreeMap.getTAZ(response.request.pickUpLocationUTM).tazId,
        reservationType = if (response.request.asPooled) Pooled else Solo,
        wheelchairRequired = response.request.withWheelchair,
        serviceName = response.rideHailManagerName
      )
    )

    eventsManager.processEvent(
      new ReplanningEvent(
        tick,
        Id.createPersonId(id),
        replanningReason,
        data.restOfCurrentTrip.head.beamLeg.travelPath.startPoint.loc.getX,
        data.restOfCurrentTrip.head.beamLeg.travelPath.startPoint.loc.getY
      )
    )

    val currentCoord = beamServices.geo.wgs2Utm(data.restOfCurrentTrip.head.beamLeg.travelPath.startPoint).loc
    val nextCoord = nextActivity(data).get.getCoord
    goto(ChoosingMode) using ChoosesModeData.validated(
      data.copy(
        currentTrip = None,
        restOfCurrentTrip = List.empty[EmbodiedBeamLeg],
        currentTripMode = None,
        passengerSchedule = PassengerSchedule(),
        numberOfReplanningAttempts = data.numberOfReplanningAttempts + 1
      ),
      currentLocation = SpaceTime(
        currentCoord,
        tick
      ),
      pendingChosenTrip = None,
      rideHail2TransitRoutingResponse = None,
      rideHail2TransitAccessResult = None,
      rideHail2TransitEgressResult = None,
      allAvailableStreetVehicles = beamVehicles.values.toVector,
      isWithinTripReplanning = true,
      excludeModes = (if (data.numberOfReplanningAttempts > 0) Set(RIDE_HAIL, RIDE_HAIL_POOLED, RIDE_HAIL_TRANSIT)
                      else Set()) ++ (if (canUseCars(currentCoord, nextCoord)) Set.empty[BeamMode]
                                      else Set(BeamMode.RIDE_HAIL, BeamMode.CAR, BeamMode.CAV))
    )(agent = this, context = "Handling failed ridehail reservation")
  }

  when(WaitingForReservationConfirmation) {
    // TRANSIT SUCCESS
    case Event(ReservationResponse(Right(response), _), _) =>
      handleSuccessfulTransitReservation(response.triggersToSchedule)
    // TRANSIT FAILURE
    case Event(
          ReservationResponse(Left(firstErrorResponse), _),
          data: BasePersonData
        ) if data.hasNextLeg =>
      logDebug(s"replanning because ${firstErrorResponse.errorCode}")

      val currentCoord = beamServices.geo.wgs2Utm(data.nextLeg.beamLeg.travelPath.startPoint).loc
      val nextCoord = nextActivity(data).get.getCoord
      val nextCoordWgs = beamServices.geo.utm2Wgs(nextCoord)
      val replanningReason = getReplanningReasonFrom(data, firstErrorResponse.errorCode.entryName)
      eventsManager.processEvent(
        new ReplanningEvent(
          _currentTick.get,
          Id.createPersonId(id),
          replanningReason,
          data.nextLeg.beamLeg.travelPath.startPoint.loc.getX,
          data.nextLeg.beamLeg.travelPath.startPoint.loc.getY,
          nextCoordWgs.getX,
          nextCoordWgs.getY
        )
      )

      val (replannedMode, excludedMode) =
        data.currentTripMode match { // Keep drive transit if we're picking up the vehicle
          case Some(mode @ (BIKE_TRANSIT | DRIVE_TRANSIT)) if isLastTripWithinTour(nextActivity(data).get) =>
            (mode, None)
          case Some(mode @ (BIKE_TRANSIT | RIDE_HAIL_TRANSIT | DRIVE_TRANSIT)) =>
            (WALK_TRANSIT, Some(mode))
          case _ => (WALK_TRANSIT, None)
        }

      goto(ChoosingMode) using ChoosesModeData.validated(
        data.copy(
          currentTrip = None,
          restOfCurrentTrip = List.empty[EmbodiedBeamLeg],
          currentTripMode = Some(replannedMode),
          passengerSchedule = PassengerSchedule(),
          numberOfReplanningAttempts = data.numberOfReplanningAttempts + 1,
          failedTrips = data.failedTrips ++ data.currentTrip.map(trip =>
            trip.copy(legs = trip.legs.filter(_.beamLeg.startTime > _currentTick.getOrElse(-1)))
          ),
          deniedBoardingLegs = data.deniedBoardingLegs + data.nextLeg
        ),
        currentLocation = SpaceTime(currentCoord, _currentTick.get),
        pendingChosenTrip = None,
        rideHail2TransitRoutingResponse = None,
        rideHail2TransitAccessResult = None,
        rideHail2TransitEgressResult = None,
        allAvailableStreetVehicles = beamVehicles.values.toVector,
        isWithinTripReplanning = true,
        excludeModes = excludedMode.toSet ++ (
          if (canUseCars(currentCoord, nextCoord)) Set.empty
          else Set(BeamMode.RIDE_HAIL, BeamMode.CAR, BeamMode.CAV)
        )
      )(
        agent = this,
        context = f"Replanning after failed transit reservation with message ${firstErrorResponse.errorCode}"
      )
  }

  when(WaitingForRideHailReservationConfirmation) {
    // RIDE HAIL DELAY
    case Event(_: DelayedRideHailResponse, data: BasePersonData) =>
      // this means ride hail manager is taking time to assign and we should complete our
      // current trigger and wait to be re-triggered by the manager
      val (_, triggerId) = releaseTickAndTriggerId()
      scheduler ! CompletionNotice(triggerId, Vector())
      stay() using data
    // RIDE HAIL DELAY SUCCESS (buffered mode of RHM)
    // we get RH response with tick and trigger so that we can start our WALKing leg at the right time
    case Event(
          TriggerWithId(RideHailResponseTrigger(tick, response: RideHailResponse), triggerId),
          data: BasePersonData
        ) if response.isSuccessful(id) =>
      //we need to save current tick in order to schedule the next trigger (StartLegTrigger)
      holdTickAndTriggerId(tick, triggerId)
      handleSuccessfulRideHailReservation(tick, response, data)
    // RIDE HAIL DELAY FAILURE
    // we use trigger for this to get triggerId back into hands of the person
    case Event(
          TriggerWithId(RideHailResponseTrigger(tick, response: RideHailResponse), triggerId),
          data: BasePersonData
        ) =>
      holdTickAndTriggerId(tick, triggerId)
      handleFailedRideHailReservation(response.error.getOrElse(UnknownInquiryIdError), response, data)
    // RIDE HAIL SUCCESS (single request mode of RHM)
    case Event(response: RideHailResponse, data: BasePersonData) if response.isSuccessful(id) =>
      handleSuccessfulRideHailReservation(_currentTick.get, response, data)
    // RIDE HAIL FAILURE (single request mode of RHM)
    case Event(response: RideHailResponse, data: BasePersonData) =>
      handleFailedRideHailReservation(response.error.getOrElse(UnknownInquiryIdError), response, data)
  }

  private def handleSuccessfulRideHailReservation(tick: Int, response: RideHailResponse, data: BasePersonData) = {
    val req = response.request
    val travelProposal = response.travelProposal.get
    val actualRideHailLegs =
      travelProposal.toEmbodiedBeamLegsForCustomer(bodyVehiclePersonId, response.rideHailManagerName)
    eventsManager.processEvent(
      new RideHailReservationConfirmationEvent(
        tick,
        Id.createPersonId(id),
        Some(travelProposal.rideHailAgentLocation.vehicleId),
        RideHailReservationConfirmationEvent.typeWhenPooledIs(req.asPooled),
        None,
        tick,
        req.departAt,
        req.quotedWaitTime,
        beamServices.geo.utm2Wgs(req.pickUpLocationUTM),
        beamServices.geo.utm2Wgs(req.destinationUTM),
        Some(actualRideHailLegs.head.beamLeg.startTime),
        response.directTripTravelProposal.map(_.travelDistanceForCustomer(bodyVehiclePersonId)),
        response.directTripTravelProposal.map(_.travelTimeForCustomer(bodyVehiclePersonId)),
        Some(travelProposal.estimatedPrice(req.customer.personId)),
        req.withWheelchair
      )
    )
    eventsManager.processEvent(
      new RideHailSkimmerEvent(
        eventTime = tick,
        tazId = beamScenario.tazTreeMap.getTAZ(req.pickUpLocationUTM).tazId,
        reservationType = if (req.asPooled) Pooled else Solo,
        serviceName = response.rideHailManagerName,
        waitTime = travelProposal.timeToCustomer(req.customer),
        costPerMile = travelProposal.estimatedPrice(req.customer.personId) /
          travelProposal.travelDistanceForCustomer(req.customer) * METERS_IN_MILE,
        wheelchairRequired = req.withWheelchair,
        vehicleIsWheelchairAccessible = travelProposal.rideHailAgentLocation.vehicleType.isWheelchairAccessible
      )
    )
    response.triggersToSchedule.foreach(scheduler ! _)
    // when we reserving a ride-hail the rest of our trip may contain an optional WALK leg before the RH leg
    val (walkLeg, tailLegs) = data.restOfCurrentTrip.span(!_.isRideHail)
    val newWalkLeg = walkLeg.map(leg => leg.copy(beamLeg = leg.beamLeg.updateStartTime(tick)))
    val otherLegs = tailLegs.dropWhile(_.isRideHail)
    val newTailLegs = EmbodiedBeamLeg.makeLegsConsistent(actualRideHailLegs ++ otherLegs)
    val newRestOfCurrentTrip = newWalkLeg ++: newTailLegs
    goto(ActuallyProcessingNextLegOrStartActivity) using data.copy(
      restOfCurrentTrip = newRestOfCurrentTrip.toList,
      rideHailReservedForLegs = actualRideHailLegs
    )
  }

  when(Waiting) {
    /*
     * Learn as passenger that it is time to board the vehicle
     */
    case Event(
          TriggerWithId(BoardVehicleTrigger(tick, vehicleToEnter, _), triggerId),
          data: BasePersonData
        ) if data.hasNextLeg =>
      val currentLeg = data.nextLeg
      logDebug(s"PersonEntersVehicle: $vehicleToEnter @ $tick")
      eventsManager.processEvent(new PersonEntersVehicleEvent(tick, id, vehicleToEnter))

      if (currentLeg.cost > 0.0) {
        currentLeg.beamLeg.travelPath.transitStops.foreach { transitStopInfo =>
          // If it doesn't have transitStopInfo, it is not a transit but a ridehailing trip
          eventsManager.processEvent(new AgencyRevenueEvent(tick, transitStopInfo.agencyId, currentLeg.cost))
        }
        eventsManager.processEvent(
          new PersonCostEvent(
            tick,
            id,
            data.currentTrip.get.tripClassifier.value,
            0.0, // incentive applies to a whole trip and is accounted for at Arrival
            0.0, // only drivers pay tolls, if a toll is in the fare it's still a fare
            currentLeg.cost
          )
        )
      }

      goto(Moving) replying CompletionNotice(triggerId) using data.copy(currentVehicle =
        vehicleToEnter +: data.currentVehicle
      )
  }

  when(Moving) {
    /*
     * Learn as passenger that it is time to alight the vehicle
     */
    case Event(
          TriggerWithId(AlightVehicleTrigger(tick, vehicleToExit, _, energyConsumedOption), triggerId),
          data: BasePersonData
        ) if data.hasNextLeg && vehicleToExit.equals(data.currentVehicle.head) =>
      updateFuelConsumed(energyConsumedOption)
      logDebug(s"PersonLeavesVehicle: $vehicleToExit @ $tick")
      eventsManager.processEvent(new PersonLeavesVehicleEvent(tick, id, vehicleToExit))
      holdTickAndTriggerId(tick, triggerId)
      goto(ProcessingNextLegOrStartActivity) using data.copy(
        restOfCurrentTrip = data.restOfCurrentTrip.tail.dropWhile(leg => leg.beamVehicleId == vehicleToExit),
        currentVehicle = data.currentVehicle.tail
      )
  }

  // Callback from DrivesVehicle. Analogous to AlightVehicleTrigger, but when driving ourselves.
  when(PassengerScheduleEmpty) {
    case Event(PassengerScheduleEmptyMessage(_, toll, triggerId, energyConsumedOption), data: BasePersonData) =>
      updateFuelConsumed(energyConsumedOption)
      val netTripCosts = data.currentTripCosts // This includes tolls because it comes from leg.cost
      if (toll > 0.0 || netTripCosts > 0.0)
        eventsManager.processEvent(
          new PersonCostEvent(
            _currentTick.get,
            matsimPlan.getPerson.getId,
            data.restOfCurrentTrip.head.beamLeg.mode.value,
            0.0,
            toll,
            netTripCosts // Again, includes tolls but "net" here means actual money paid by the person
          )
        )
      val dataForNextLegOrActivity = if (data.restOfCurrentTrip.head.unbecomeDriverOnCompletion) {
        data.copy(
          restOfCurrentTrip = data.restOfCurrentTrip.tail,
          currentVehicle = if (data.currentVehicle.size > 1) data.currentVehicle.tail else Vector(),
          currentTripCosts = 0.0
        )
      } else {
        data.copy(
          restOfCurrentTrip = data.restOfCurrentTrip.tail,
          currentVehicle = Vector(body.id),
          currentTripCosts = 0.0
        )
      }
      if (data.restOfCurrentTrip.head.unbecomeDriverOnCompletion) {
        val vehicleToExit = data.currentVehicle.head
        currentBeamVehicle.unsetDriver()
        nextNotifyVehicleResourceIdle.foreach(notifyVehicleIdle =>
          currentBeamVehicle.getManager match {
            case Some(manager) => manager ! notifyVehicleIdle
            case None if BeamVehicle.isSharedTeleportationVehicle(currentBeamVehicle.id) =>
              logger.debug(
                s"Dropping shared teleportation vehicle ${currentBeamVehicle.id} without idle notification"
              )
            case None =>
              logger.error(
                s"Vehicle ${currentBeamVehicle.id} does not have a manager, " +
                s"so I can't notify anyone it is idle"
              )
          }
        )
        eventsManager.processEvent(
          new PersonLeavesVehicleEvent(_currentTick.get, Id.createPersonId(id), vehicleToExit)
        )
        if (currentBeamVehicle != body) {
          if (currentBeamVehicle.beamVehicleType.vehicleCategory != Bike) {
            if (currentBeamVehicle.stall.isEmpty) {
              //TODO: Check whether this is actually a problem!
              logger.debug("Expected currentBeamVehicle.stall to be defined.")
            }
          }
          if (
            (currentBeamVehicle.isSharedVehicle && !BeamVehicle.isEmergencyVehicle(
              currentBeamVehicle.id
            )) || BeamVehicle.isSharedTeleportationVehicle(currentBeamVehicle.id)
          ) {
            // Is a shared vehicle. Give it up.
            currentBeamVehicle.getManager match {
              case Some(manager) =>
                manager ! ReleaseVehicle(currentBeamVehicle, triggerId)
              case _ if BeamVehicle.isSharedTeleportationVehicle(currentBeamVehicle.id) =>
                logger.debug(
                  s"Dropping shared teleportation vehicle ${currentBeamVehicle.id} without manager release"
                )
              case _ =>
                logger.warn(s"Giving up vehicle ${currentBeamVehicle.id}, which doesn't have a manager set")
            }
            beamVehicles -= data.currentVehicle.head
          }
        }
      }
      goto(ProcessingNextLegOrStartActivity) using dataForNextLegOrActivity

  }

  when(ReadyToChooseParking, stateTimeout = Duration.Zero) {
    case Event(
          StateTimeout,
          data: BasePersonData
        ) if data.hasNextLeg =>
      val (trip, cost) = if (data.enrouteData.isInEnrouteState) {
        log.debug("ReadyToChooseParking, enroute trip: {}", data.restOfCurrentTrip.toString())
        // if enroute, keep the original trip and cost
        (data.restOfCurrentTrip, data.currentTripCosts)
      } else {
        log.debug("ReadyToChooseParking, trip: {}", data.restOfCurrentTrip.tail.toString())
        // "head" of the current trip is travelled, and returning rest of the trip
        // adding the cost of the "head" of the trip to the current cost
        (data.restOfCurrentTrip.tail, data.currentTripCosts + data.nextLeg.cost)
      }

      goto(ChoosingParkingSpot) using data.copy(restOfCurrentTrip = trip, currentTripCosts = cost)
  }

  onTransition { case _ -> _ =>
    unstashAll()
  }

  when(TryingToBoardVehicle) {
    case Event(Boarded(vehicle, _), _: BasePersonData) =>
      beamVehicles.put(vehicle.id, ActualVehicle(vehicle))
      potentiallyChargingBeamVehicles.remove(vehicle.id)
      goto(ProcessingNextLegOrStartActivity)
    case Event(NotAvailable(_), basePersonData: BasePersonData) =>
      log.warning(f"${this.id} replanning because vehicle not available when trying to board")
      val replanningReason = getReplanningReasonFrom(basePersonData, ReservationErrorCode.ResourceUnavailable.entryName)
      val currentCoord =
        beamServices.geo.wgs2Utm(basePersonData.restOfCurrentTrip.head.beamLeg.travelPath.startPoint).loc
      eventsManager.processEvent(
        new ReplanningEvent(
          _currentTick.get,
          Id.createPersonId(id),
          replanningReason,
          basePersonData.restOfCurrentTrip.head.beamLeg.travelPath.startPoint.loc.getX,
          basePersonData.restOfCurrentTrip.head.beamLeg.travelPath.startPoint.loc.getY
        )
      )

      val nextAct = nextActivity(basePersonData).get
      val nextCoord = nextAct.getCoord
      // Change -- just switch back to walk_transit
      // Have to give up my mode as well, perhaps there's no option left for driving.
      logger.warn(
        s"Setting TripModeChoiceStrategy(None) during replanning on activity element instead of trip: person=${this.id}, " +
        s"activityType=${nextAct.getType}, coord=${nextCoord}, trip=${_experiencedBeamPlan.getTripContaining(nextAct)}"
      )
      _experiencedBeamPlan.putStrategy(nextAct, TripModeChoiceStrategy(mode = None))
      val parentStrategy = getParentTourStrategy(basePersonData)
      val effectiveParentVehicle = ChoosesMode.effectiveParentTourVehicle(parentStrategy)
      val (updatedTourMode, updatedTourPersonalVehicle): (Option[BeamTourMode], Option[Id[BeamVehicle]]) =
        if (nextAct.getType.equalsIgnoreCase("Home")) { (None, None) }
        else {
          (
            basePersonData.currentTourMode,
            sanitizeTourVehicleId(
              basePersonData.currentTourPersonalVehicle,
              effectiveParentVehicle,
              parentStrategy.isDefined
            )
          )
        }
      goto(ChoosingMode) using ChoosesModeData.validated(
        basePersonData.copy(
          currentTrip = None,
          restOfCurrentTrip = List.empty[EmbodiedBeamLeg],
          currentTripMode = Some(WALK_TRANSIT),
          currentTourPersonalVehicle = sanitizeTourVehicleId(
            updatedTourPersonalVehicle,
            effectiveParentVehicle,
            parentStrategy.isDefined
          ),
          passengerSchedule = PassengerSchedule(),
          numberOfReplanningAttempts = basePersonData.numberOfReplanningAttempts + 1,
          failedTrips = basePersonData.failedTrips ++ basePersonData.currentTrip.map(trip =>
            trip.copy(legs = trip.legs.filter(_.beamLeg.startTime > _currentTick.getOrElse(-1)))
          ),
          deniedBoardingLegs = basePersonData.deniedBoardingLegs ++ basePersonData.restOfCurrentTrip.headOption
        ),
        SpaceTime(currentCoord, _currentTick.get),
        isWithinTripReplanning = true,
        pendingChosenTrip = None,
        rideHail2TransitRoutingResponse = None,
        rideHail2TransitAccessResult = None,
        rideHail2TransitEgressResult = None,
        excludeModes =
          if (canUseCars(currentCoord, nextCoord)) Set.empty
          else Set(BeamMode.RIDE_HAIL, BeamMode.CAR, BeamMode.CAV)
      )(agent = this, context = "Replanning after failing to board transit vehicle")
  }

  when(EnrouteRefueling) {
    case Event(_: StartingRefuelSession, _) =>
      val (_, triggerId) = releaseTickAndTriggerId()
      scheduler ! CompletionNotice(triggerId)
      stay
    case Event(_: WaitingToCharge, _) =>
      stay
    case Event(EndingRefuelSession(tick, _, triggerId), data: BasePersonData) =>
      val (updatedTick, updatedData) = createStallToDestTripForEnroute(data, tick)
      if (_currentTick.isEmpty)
        holdTickAndTriggerId(updatedTick, triggerId)
      chargingNetworkManager ! ChargingUnplugRequest(tick, id, currentBeamVehicle, triggerId)
      stay using updatedData
    case Event(UnpluggingVehicle(tick, _, vehicle, _, energyCharged), data: BasePersonData) =>
      log.debug(s"Vehicle ${vehicle.id} ended charging and it is not handled by the CNM at tick $tick")
      handleReleasingParkingSpot(tick, vehicle, Some(energyCharged), id, parkingManager, beamServices)
      goto(ProcessingNextLegOrStartActivity) using data
    case Event(UnhandledVehicle(tick, _, vehicle, _), data: BasePersonData) =>
      log.error(
        s"Vehicle ${vehicle.id} is not handled by the CNM at tick $tick. Something is broken." +
        s"the agent will now disconnect the vehicle ${currentBeamVehicle.id} to let the simulation continue!"
      )
      handleReleasingParkingSpot(tick, vehicle, None, id, parkingManager, beamServices)
      goto(ProcessingNextLegOrStartActivity) using data
  }

  private def createStallToDestTripForEnroute(data: BasePersonData, startTime: Int): (Int, BasePersonData) = {
    // read preserved car legs to head back to original destination
    // append walk legs around them, update start time and make legs consistent
    // unset reserved charging stall
    // unset enroute state, and update `data` with new legs
    val stall2DestinationCarLegs = data.enrouteData.stall2DestLegs
    val walkStart = data.currentTrip.head.legs.head
    val walkRest = data.currentTrip.head.legs.last
    val newCurrentTripLegs: Vector[EmbodiedBeamLeg] =
      EmbodiedBeamLeg.makeLegsConsistent(walkStart +: (stall2DestinationCarLegs :+ walkRest), startTime)
    val newRestOfTrip: Vector[EmbodiedBeamLeg] = newCurrentTripLegs.tail
    (
      newRestOfTrip.head.beamLeg.startTime,
      data.copy(
        currentTrip = Some(EmbodiedBeamTrip(newCurrentTripLegs)),
        restOfCurrentTrip = newRestOfTrip.toList,
        enrouteData = EnrouteData()
      )
    )
  }

  when(ProcessingNextLegOrStartActivity, stateTimeout = Duration.Zero) {
    case Event(StateTimeout, data: BasePersonData) if data.shouldReserveRideHail() =>
      generateLegSkimData(_currentTick.get, data.accomplishedLegs, data.currentActivityIndex, nextActivity(data))
      // Doing RH reservation before we start walking to our pickup location
      val ridehailTrip = data.restOfCurrentTrip.dropWhile(!_.isRideHail)
      doRideHailReservation(data.nextLeg.beamLeg.startTime, data.nextLeg.beamLeg.endTime, ridehailTrip)
      goto(WaitingForRideHailReservationConfirmation)
    case Event(StateTimeout, data: BasePersonData) =>
      generateLegSkimData(_currentTick.get, data.accomplishedLegs, data.currentActivityIndex, nextActivity(data))
      goto(ActuallyProcessingNextLegOrStartActivity)
  }

  when(ActuallyProcessingNextLegOrStartActivity, stateTimeout = Duration.Zero) {
    case Event(StateTimeout, data: BasePersonData) if data.hasNextLeg && data.nextLeg.asDriver =>
      // Declaring a function here because this case is already so convoluted that I require a return
      // statement from within.
      // TODO: Refactor.
      def nextState: FSM.State[BeamAgentState, PersonData] = {
        val currentVehicleForNextState =
          if (data.currentVehicle.isEmpty || data.currentVehicle.head != data.nextLeg.beamVehicleId) {
            beamVehicles(data.nextLeg.beamVehicleId) match {
              case t @ Token(_, manager, _) =>
                manager ! TryToBoardVehicle(t, self, getCurrentTriggerIdOrGenerate)
                return goto(TryingToBoardVehicle)
              case _: ActualVehicle =>
              // That's fine, continue
            }
            eventsManager.processEvent(
              new PersonEntersVehicleEvent(
                _currentTick.get,
                Id.createPersonId(id),
                data.nextLeg.beamVehicleId
              )
            )
            data.nextLeg.beamVehicleId +: data.currentVehicle
          } else {
            data.currentVehicle
          }
        val legsToInclude = data.restOfCurrentTrip.takeWhile(_.beamVehicleId == data.nextLeg.beamVehicleId)
        val newPassengerSchedule = PassengerSchedule().addLegs(legsToInclude.map(_.beamLeg))

        // Enroute block
        // calculate whether enroute charging required or not.
        val vehicle = beamVehicles(data.nextLeg.beamVehicleId).vehicle
        val needEnroute = if (vehicle.isEV && !vehicle.isRideHail) {
          val enrouteConfig = beamServices.beamConfig.beam.agentsim.agents.vehicles.enroute
          val vehicleTrip = legsToInclude
          val totalDistance: Double = vehicleTrip.map(_.beamLeg.travelPath.distanceInM).sum
          // Calculating distance to cross before enroute charging
          val refuelRequiredThresholdInMeters = totalDistance + enrouteConfig.refuelRequiredThresholdOffsetInMeters
          val noRefuelThresholdInMeters = totalDistance + enrouteConfig.noRefuelThresholdOffsetInMeters
          val originUtm = vehicle.spaceTime.loc
          val lastLeg = vehicleTrip.last.beamLeg
          val destinationUtm = beamServices.geo.wgs2Utm(lastLeg.travelPath.endPoint.loc)
          //sometimes this distance is zero which causes parking stall search to get stuck
          val distUtm = geo.distUTMInMeters(originUtm, destinationUtm)
          val distanceWrtBatteryCapacity = totalDistance / vehicle.beamVehicleType.getTotalRange
          if (
            distanceWrtBatteryCapacity > enrouteConfig.remainingDistanceWrtBatteryCapacityThreshold ||
            totalDistance < enrouteConfig.noRefuelAtRemainingDistanceThresholdInMeters ||
            distUtm < enrouteConfig.noRefuelAtRemainingDistanceThresholdInMeters
          ) false
          else vehicle.isRefuelNeeded(refuelRequiredThresholdInMeters, noRefuelThresholdInMeters)
        } else {
          false
        }

        def sendCompletionNoticeAndScheduleStartLegTrigger(): Unit = {
          val tick = _currentTick.get
          val triggerId = _currentTriggerId.get
          scheduler ! CompletionNotice(
            triggerId,
            if (data.nextLeg.beamLeg.endTime > lastTickOfSimulation) Vector.empty
            else Vector(ScheduleTrigger(StartLegTrigger(tick, data.nextLeg.beamLeg), self))
          )
        }

        // decide next state to go, whether we need to complete the trigger, start a leg or both
        val stateToGo = {
          if (data.nextLeg.beamLeg.mode == CAR || vehicle.isSharedVehicle) {
            if (!needEnroute) sendCompletionNoticeAndScheduleStartLegTrigger()
            ReleasingParkingSpot
          } else {
            sendCompletionNoticeAndScheduleStartLegTrigger()
            releaseTickAndTriggerId()
            WaitingToDrive
          }
        }

        val updatedData = data.copy(
          currentVehicle = currentVehicleForNextState,
          passengerSchedule = newPassengerSchedule,
          currentLegPassengerScheduleIndex = 0,
          enrouteData = if (needEnroute) data.enrouteData.copy(isInEnrouteState = true) else data.enrouteData
        )

        goto(stateToGo) using updatedData
      }
      nextState

    // TRANSIT but too late
    case Event(StateTimeout, data: BasePersonData)
        if data.hasNextLeg && data.nextLeg.beamLeg.mode.isTransit &&
          ((data.nextLeg.beamLeg.startTime < _currentTick.get) || (_currentTick.get > getLastTransitTripTime(
            beamServices.beamConfig
          ))) =>
      val nextAct = nextActivity(data)
      // We've missed the bus. This occurs when something takes longer than planned (based on the
      // initial inquiry). So we replan but change trip mode to WALK_TRANSIT since we've already done our non-transit
      // portion.
      log.debug(
        "Agent {} missed transit pickup on {} trip, late by {} sec",
        id,
        data.currentTripMode.map(_.value).getOrElse("None"),
        _currentTick.get - data.nextLeg.beamLeg.startTime
      )

      val replanningReason = getReplanningReasonFrom(data, ReservationErrorCode.MissedTransitPickup.entryName)
      val currentCoord = beamServices.geo.wgs2Utm(data.nextLeg.beamLeg.travelPath.startPoint).loc
      eventsManager.processEvent(
        new ReplanningEvent(
          _currentTick.get,
          Id.createPersonId(id),
          replanningReason,
          data.nextLeg.beamLeg.travelPath.startPoint.loc.getX,
          data.nextLeg.beamLeg.travelPath.startPoint.loc.getY
        )
      )

      val (replannedMode, excludedMode) =
        data.currentTripMode match { // Keep drive transit if we're picking up the vehicle
          case Some(mode @ (BIKE_TRANSIT | DRIVE_TRANSIT)) if isLastTripWithinTour(nextAct.get) =>
            (mode, None)
          case Some(mode @ (BIKE_TRANSIT | RIDE_HAIL_TRANSIT | DRIVE_TRANSIT)) =>
            (WALK_TRANSIT, Some(mode))
          case _ => (WALK_TRANSIT, None)
        }

      val nextCoord = nextAct.get.getCoord
      goto(ChoosingMode) using ChoosesModeData.validated(
        personData = data
          .copy(
            currentTripMode = Some(replannedMode),
            passengerSchedule = PassengerSchedule(),
            numberOfReplanningAttempts = data.numberOfReplanningAttempts + 1,
            failedTrips = data.failedTrips ++ data.currentTrip.toVector,
            deniedBoardingLegs = data.deniedBoardingLegs + data.nextLeg
          ),
        currentLocation = SpaceTime(currentCoord, _currentTick.get),
        pendingChosenTrip = None,
        rideHail2TransitRoutingResponse = None,
        rideHail2TransitAccessResult = None,
        rideHail2TransitEgressResult = None,
        allAvailableStreetVehicles = beamVehicles.values.toVector,
        isWithinTripReplanning = true,
        excludeModes = excludedMode.toSet ++ (if (canUseCars(currentCoord, nextCoord)) Set.empty
                                              else Set(BeamMode.RIDE_HAIL, BeamMode.CAR, BeamMode.CAV))
      )(agent = this, context = "Replanning after showing up late to transit leg")
    // TRANSIT
    case Event(StateTimeout, data: BasePersonData) if data.hasNextLeg && data.nextLeg.beamLeg.mode.isTransit =>
      val resRequest = TransitReservationRequest(
        data.nextLeg.beamLeg.travelPath.transitStops.get.fromIdx,
        data.nextLeg.beamLeg.travelPath.transitStops.get.toIdx,
        PersonIdWithActorRef(id, self),
        getCurrentTriggerIdOrGenerate
      )
      TransitDriverAgent.selectByVehicleId(data.nextLeg.beamVehicleId) ! resRequest
      goto(WaitingForReservationConfirmation)
    // RIDE_HAIL
    case Event(StateTimeout, data: BasePersonData) if data.hasNextLeg && data.nextLeg.isRideHail =>
      val (_, triggerId) = releaseTickAndTriggerId()
      scheduler ! CompletionNotice(triggerId)
      // we have already reserved RideHail now we need to wait for boarding a vehicle
      goto(Waiting)
    // CAV but too late
    // TODO: Refactor so it uses literally the same code block as transit
    case Event(StateTimeout, data: BasePersonData)
        if data.hasNextLeg && data.nextLeg.beamLeg.startTime < _currentTick.get =>
      // We've missed the CAV. This occurs when something takes longer than planned (based on the
      // initial inquiry). So we replan but change tour mode to WALK_TRANSIT since we've already done our non-transit
      // portion.
      log.warning("Missed CAV pickup, late by {} sec", _currentTick.get - data.nextLeg.beamLeg.startTime)

      val replanningReason = getReplanningReasonFrom(data, ReservationErrorCode.MissedTransitPickup.entryName)
      val currentCoord = beamServices.geo.wgs2Utm(data.nextLeg.beamLeg.travelPath.startPoint).loc
      eventsManager.processEvent(
        new ReplanningEvent(
          _currentTick.get,
          Id.createPersonId(id),
          replanningReason,
          data.nextLeg.beamLeg.travelPath.startPoint.loc.getX,
          data.nextLeg.beamLeg.travelPath.startPoint.loc.getY
        )
      )

      val nextCoord = nextActivity(data).get.getCoord
      goto(ChoosingMode) using ChoosesModeData.validated(
        personData = data
          .copy(
            currentTripMode = None,
            passengerSchedule = PassengerSchedule(),
            numberOfReplanningAttempts = data.numberOfReplanningAttempts + 1
          ),
        currentLocation = SpaceTime(currentCoord, _currentTick.get),
        pendingChosenTrip = None,
        rideHail2TransitRoutingResponse = None,
        rideHail2TransitAccessResult = None,
        rideHail2TransitEgressResult = None,
        isWithinTripReplanning = true,
        excludeModes =
          if (canUseCars(currentCoord, nextCoord)) Set.empty
          else Set(BeamMode.RIDE_HAIL, BeamMode.CAR, BeamMode.CAV)
      )(agent = this, context = "Replanning after missed CAV pickup")
    // CAV
    // TODO: Refactor so it uses literally the same code block as transit
    case Event(StateTimeout, data: BasePersonData) if data.hasNextLeg =>
      val legSegment = data.restOfCurrentTrip.takeWhile(leg => leg.beamVehicleId == data.nextLeg.beamVehicleId)
      val resRequest = ReservationRequest(
        legSegment.head.beamLeg,
        legSegment.last.beamLeg,
        PersonIdWithActorRef(id, self),
        getCurrentTriggerIdOrGenerate
      )
      context.actorSelection(
        householdRef.path.child(HouseholdCAVDriverAgent.idFromVehicleId(data.nextLeg.beamVehicleId).toString)
      ) ! resRequest
      goto(WaitingForReservationConfirmation)

    case Event(
          StateTimeout,
          data: BasePersonData
        ) if data.currentTripModeIsIn(HOV2_TELEPORTATION, HOV3_TELEPORTATION) =>
      nextActivity(data) match {
        case Some(activity) =>
          val (tick, triggerId) = releaseTickAndTriggerId()
          val activityEndTime = calculateActivityEndTime(activity, tick)
          activity.setStartTime(tick.toDouble)
          activity.setEndTime(activityEndTime)

          assert(activity.getLinkId != null)
          eventsManager.processEvent(
            new PersonArrivalEvent(tick, id, activity.getLinkId, CAR.value)
          )

          eventsManager.processEvent(
            new ActivityStartEvent(
              tick,
              id,
              activity.getLinkId,
              activity.getFacilityId,
              activity.getType,
              null
            )
          )

          val nextLegDepartureTime =
            if (activityEndTime > tick + beamServices.beamConfig.beam.agentsim.schedulerParallelismWindow) {
              activityEndTime.toInt
            } else {
              logger.debug(
                "Moving back next activity end time from {} to {} to avoid parallelism issues when teleporting",
                activityEndTime,
                tick + beamServices.beamConfig.beam.agentsim.schedulerParallelismWindow
              )
              tick + beamServices.beamConfig.beam.agentsim.schedulerParallelismWindow
            }

          scheduler ! CompletionNotice(
            triggerId,
            Vector(ScheduleTrigger(ActivityEndTrigger(nextLegDepartureTime), self))
          )

          val nextTripTourPersonalVehicle = if (activity.getType.equalsIgnoreCase("Home")) {
            None
          } else {
            val parentStrategy = getParentTourStrategy(data)
            sanitizeTourVehicleId(
              data.currentTourPersonalVehicle,
              ChoosesMode.effectiveParentTourVehicle(parentStrategy),
              parentStrategy.isDefined
            )
          }
          goto(PerformingActivity) using data.copy(
            currentActivityIndex = data.currentActivityIndex + 1,
            currentTrip = None,
            restOfCurrentTrip = List(),
            currentTripMode = None,
            currentTourPersonalVehicle = nextTripTourPersonalVehicle,
            passengerSchedule = PassengerSchedule(),
            hasDeparted = false
          )
        case None =>
          logDebug("PersonAgent nextActivity returned None")
          val (_, triggerId) = releaseTickAndTriggerId()
          scheduler ! CompletionNotice(triggerId)
          stop
      }
    // NEXT ACTIVITY
    case Event(StateTimeout, data: BasePersonData) if data.currentTrip.isDefined =>
      val currentTrip = data.currentTrip.get
      nextActivity(data) match {
        case Some(activity) =>
          val (tick, triggerId) = releaseTickAndTriggerId()
          val activityEndTime = calculateActivityEndTime(activity, tick)

          // Report travelled distance for inclusion in experienced plans.
          // We currently get large unaccountable differences in round trips, e.g. work -> home may
          // be twice as long as home -> work. Probably due to long links, and the location of the activity
          // on the link being undefined.
          eventsManager.processEvent(
            new TeleportationArrivalEvent(
              tick,
              id,
              currentTrip.legs.map(l => l.beamLeg.travelPath.distanceInM).sum,
              data.currentTripMode.map(_.matsimMode).getOrElse("")
            )
          )
          assert(activity.getLinkId != null)
          eventsManager.processEvent(
            new PersonArrivalEvent(tick, id, activity.getLinkId, currentTrip.tripClassifier.value)
          )
          val incentive = beamScenario.modeIncentives.computeIncentive(attributes, currentTrip.tripClassifier)
          if (incentive > 0.0)
            eventsManager.processEvent(
              new PersonCostEvent(
                tick,
                id,
                currentTrip.tripClassifier.value,
                math.min(incentive, currentTrip.costEstimate),
                0.0,
                0.0 // the cost as paid by person has already been accounted for, this event is just about the incentive
              )
            )
          data.failedTrips.foreach(uncompletedTrip =>
            generateSkimData(
              tick,
              uncompletedTrip,
              failedTrip = true,
              data.currentActivityIndex,
              currentActivity(data),
              nextActivity(data)
            )
          )
          val correctedTrip = correctTripEndTime(data.currentTrip.get, tick, body.id, body.beamVehicleType.id)
          generateSkimData(
            tick,
            correctedTrip,
            failedTrip = false,
            data.currentActivityIndex,
            currentActivity(data),
            nextActivity(data)
          )
          resetFuelConsumed()
          val activityStartEvent = new ActivityStartEvent(
            tick,
            id,
            activity.getLinkId,
            activity.getFacilityId,
            activity.getType,
            null
          )
          eventsManager.processEvent(activityStartEvent)
          activity.setStartTime(tick.toDouble)

          val nextLegDepartureTime =
            if (activityEndTime > tick + beamServices.beamConfig.beam.agentsim.schedulerParallelismWindow) {
              activityEndTime.toInt
            } else {
              logger.debug(
                "Moving back next activity end time from {} to {} to avoid parallelism issues, currently on trip {}",
                activityEndTime,
                tick + beamServices.beamConfig.beam.agentsim.schedulerParallelismWindow,
                currentTrip
              )
              tick + beamServices.beamConfig.beam.agentsim.schedulerParallelismWindow
            }

          scheduler ! CompletionNotice(
            triggerId,
            Vector(ScheduleTrigger(ActivityEndTrigger(nextLegDepartureTime), self))
          )
          val currentTourAtArrival = currentTour(data)
          val currentTourStrategy = _experiencedBeamPlan.getStrategy[TourModeChoiceStrategy](currentTourAtArrival)

          goto(PerformingActivity) using data.copy(
            currentActivityIndex = data.currentActivityIndex + 1,
            currentTrip = None,
            restOfCurrentTrip = List(),
            currentTripMode = None,
            currentTourPersonalVehicle = {
              val parentStrategyOpt = getParentTourStrategy(data)
              val onSubtour = parentStrategyOpt.isDefined
              val parentTourVehicleId = ChoosesMode.effectiveParentTourVehicle(parentStrategyOpt)
              sanitizeTourVehicleId(data.currentTourPersonalVehicle, parentTourVehicleId, onSubtour) match {
                case Some(personalVehId) if beamVehicles.contains(personalVehId) =>
                  val personalVeh = beamVehicles(personalVehId).asInstanceOf[ActualVehicle].vehicle
                  if (atHome(activity) && _experiencedBeamPlan.isLastElementInTour(activity)) {
                    val nextActivityAfterArrival = _experiencedBeamPlan.activities.lift(data.currentActivityIndex + 2)
                    val nextTourStrategyOpt =
                      nextActivityAfterArrival.map(_experiencedBeamPlan.getTourStrategy[TourModeChoiceStrategy])
                    val nextTourReason =
                      nextTourStrategyOpt.filter(_.tourVehicle.contains(personalVehId)).flatMap { _ =>
                        val isEV =
                          personalVeh.beamVehicleType.primaryFuelType == beam.agentsim.agents.vehicles.FuelType.Electricity
                        // Note: HouseholdAttributes only tracks householdSize, not licensed driver count.
                        // Treating householdSize == 1 as single-driver is standard across BEAM; a single parent with
                        // children will be treated as multi-member and release the vehicle, which is the safe direction.
                        val isSingleDriver = attributes.householdAttributes.householdSize == 1
                        if (!isEV && isSingleDriver) {
                          Some(
                            s"next activity's tour strategy still references vehicle $personalVehId (single-driver, non-EV)"
                          )
                        } else None
                      }

                    val suppressReleaseReasons = Vector(
                      nextTourReason
                    ).flatten

                    val postArrivalLookahead =
                      s"postArrivalNextActivity=${nextActivityAfterArrival.map(_.getType).getOrElse("none")}, " +
                      s"postArrivalNextTourStrategy=${nextTourStrategyOpt.getOrElse("none")}"

                    if (suppressReleaseReasons.nonEmpty) {
                      logger.debug(
                        s"Suppressing release of vehicle $personalVehId for person ${this.id} at end-of-tour home " +
                        s"arrival because ${suppressReleaseReasons.mkString("; ")}. $postArrivalLookahead"
                      )
                      logTourVehicleDiagnostics(
                        data,
                        beamVehicles.values.toVector,
                        "Arriving at home on last element in current tour",
                        s"suppressed release of vehicle $personalVehId because ${suppressReleaseReasons.mkString("; ")}; " +
                        postArrivalLookahead
                      )
                      sanitizeTourVehicleId(data.currentTourPersonalVehicle, parentTourVehicleId, onSubtour)
                    } else {
                      val personalVehState = beamVehicles(personalVeh.id)
                      beamVehicles -= personalVeh.id
                      if (BeamVehicle.isSharedTeleportationVehicle(personalVeh.id)) {
                        logger.debug(
                          s"Dropping shared teleportation vehicle ${personalVeh.id} at home arrival without manager release"
                        )
                      } else {
                        potentiallyChargingBeamVehicles.put(personalVeh.id, personalVehState)
                        personalVeh.getManager match {
                          case Some(manager) =>
                            manager ! ReleaseVehicle(personalVeh, triggerId)
                          case _ =>
                            logger.warn(s"Giving up vehicle ${personalVeh.id}, which doesn't have a manager set")
                        }
                      }
                      None
                    }
                  } else if (_experiencedBeamPlan.isLastElementInTour(activity)) {
                    parentStrategyOpt match {
                      case Some(parentStrategy) =>
                        // Here we're coming out of a nested tour and need to get the tour of our parent vehicle
                        val effectiveParentVehicle = ChoosesMode.effectiveParentTourVehicle(Some(parentStrategy))
                        if (effectiveParentVehicle.isEmpty && BeamVehicle.isEmergencyVehicle(personalVehId)) {
                          // Subtour emergency vehicle under walk-based parent should be released when subtour ends
                          beamVehicles -= personalVeh.id
                          personalVeh.getManager match {
                            case Some(manager) =>
                              manager ! ReleaseVehicle(personalVeh, triggerId)
                            case _ =>
                              logger.warn(s"Giving up vehicle ${personalVeh.id}, which doesn't have a manager set")
                          }
                          None
                        } else {
                          sanitizeTourVehicleId(
                            effectiveParentVehicle.orElse(currentTourStrategy.tourVehicle),
                            effectiveParentVehicle,
                            onSubTour = true
                          )
                        }
                      case _ if this.id.toString.startsWith(FREIGHT_ID_PREFIX) =>
                        logger.debug(
                          s"Person ${this.id}: Completed freight tour at ${activity.getType}, keeping vehicle $personalVehId"
                        )
                        sanitizeTourVehicleId(data.currentTourPersonalVehicle)
                      case _ =>
                        logger.warn(
                          s"Starting a ${activity.getType} activity, and the" +
                          s" next ${_experiencedBeamPlan.getPlanElements.asScala
                            .lift(data.currentActivityIndex + 2)
                            .map(x => x.toString)
                            .getOrElse("HOME")}, but not currently on a " +
                          s"subtour. Keeping my current vehicle. Perhaps there was a malformed tour for " +
                          s"person ${this.id}: ${currentTourAtArrival.activities.map(act => act.getType + "->")}"
                        )
                        sanitizeTourVehicleId(data.currentTourPersonalVehicle)
                    }
                  } else {
                    sanitizeTourVehicleId(data.currentTourPersonalVehicle, parentTourVehicleId, onSubtour)
                  }
                case Some(personalVehId) if BeamVehicle.isSharedTeleportationVehicle(personalVehId) =>
                  logger.debug(
                    s"Shared teleportation vehicle $personalVehId was already dropped for person ${this.id}"
                  )
                  None
                case Some(personalVehId) =>
                  logger.error(
                    s"Vehicle ${personalVehId.toString} seems to have disappeared. " +
                    s"person=${this.id}, activity=${activity.getType}, currentActivityIndex=${data.currentActivityIndex}, " +
                    s"currentTourStrategy=${_experiencedBeamPlan.getStrategy[TourModeChoiceStrategy](currentTour(data))}, " +
                    s"parentTourStrategy=${getParentTourStrategy(data)}, availableBeamVehicles=${beamVehicles.keys
                      .mkString(", ")}, " +
                    s"currentTrip=${data.currentTrip}, restOfCurrentTrip=${data.restOfCurrentTrip}"
                  )
                  logger.warn("Events leading up to this point:\n\t" + getLog.mkString("\n\t"))
                  sanitizeTourVehicleId(data.currentTourPersonalVehicle, parentTourVehicleId, onSubtour)
                case _ =>
                  None
              }
            },
            passengerSchedule = PassengerSchedule(),
            hasDeparted = false,
            rideHailReservedForLegs = IndexedSeq.empty
          )
        case None =>
          logDebug("PersonAgent nextActivity returned None")
          val (_, triggerId) = releaseTickAndTriggerId()
          scheduler ! CompletionNotice(triggerId)
          stop
      }
  }

  def getTazFromActivity(activity: Activity, tazTreeMap: TAZTreeMap): Id[TAZ] = {
    val linkId = Option(activity.getLinkId).getOrElse(
      Id.createLinkId(
        beamServices.geo
          .getNearestR5EdgeToUTMCoord(
            beamServices.beamScenario.transportNetwork.streetLayer,
            activity.getCoord,
            beamScenario.beamConfig.beam.routing.r5.linkRadiusMeters
          )
          .toString
      )
    )
    tazTreeMap
      .getTAZfromLink(linkId)
      .map(_.tazId)
      .getOrElse(tazTreeMap.getTAZ(activity.getCoord).tazId)
  }

  /**
    * Do RH reservation
    * @param restOfCurrentTrip it must start with a RH leg that is the subject of reservation
    */
  private def doRideHailReservation(
    currentTick: Int,
    departureTime: Int,
    restOfCurrentTrip: List[EmbodiedBeamLeg]
  ): Unit = {
    val rideHailLeg = restOfCurrentTrip.head
    val rhVehicleId = rideHailLeg.beamVehicleId
    val rideHailLegEndpoint =
      restOfCurrentTrip.takeWhile(_.beamVehicleId == rhVehicleId).last.beamLeg.travelPath.endPoint.loc

    if (rideHailLeg.rideHailManagerName.isEmpty) {
      logger.error(f"Why are we trying to reserve a ridehail trip on a dummy leg? Current trip: $restOfCurrentTrip")
    }

    rideHailManager ! RideHailRequest(
      ReserveRide(rideHailLeg.rideHailManagerName.get),
      PersonIdWithActorRef(id, self),
      beamServices.geo.wgs2Utm(rideHailLeg.beamLeg.travelPath.startPoint.loc),
      departureTime,
      beamServices.geo.wgs2Utm(rideHailLegEndpoint),
      asPooled = rideHailLeg.isPooledTrip,
      withWheelchair = wheelchairUser,
      requestTime = currentTick,
      quotedWaitTime = Some(rideHailLeg.beamLeg.startTime - departureTime),
      requester = self,
      rideHailServiceSubscription = attributes.rideHailServiceSubscription,
      triggerId = getCurrentTriggerIdOrGenerate
    )

    eventsManager.processEvent(
      new ReserveRideHailEvent(
        currentTick.toDouble,
        id,
        departureTime,
        rideHailLeg.beamLeg.travelPath.startPoint.loc,
        rideHailLegEndpoint,
        wheelchairUser
      )
    )
  }

  protected def getOriginAndDestinationFromGeoMap(
    currentAct: Activity,
    maybeNextAct: Option[Activity]
  ): (String, String) = {
    // Selecting the geoMap with highest resolution by comparing their number of zones
    val geoMap = beamScenario.tazTreeMapForASimSkimmer
    val (origin, destination) = if (geoMap.tazListContainsGeoms) {
      val origGeo = getTazFromActivity(currentAct, geoMap).toString
      val destGeo = maybeNextAct.map(act => getTazFromActivity(act, geoMap).toString).getOrElse("NA")
      (origGeo, destGeo)
    } else {
      (
        geoMap.getTAZ(currentAct.getCoord).tazId.toString,
        maybeNextAct.map(act => geoMap.getTAZ(act.getCoord).tazId.toString).getOrElse("NA")
      )
    }
    (origin, destination)
  }

  private def processActivitySimSkimmerEvent(
    currentAct: Activity,
    maybeNextAct: Option[Activity],
    odSkimmerEvent: ODSkimmerEvent,
    currentActivityIndex: Int
  ): Unit = {
    val (origin, destination) = getOriginAndDestinationFromGeoMap(currentAct, maybeNextAct)
    val tollInDollars = odSkimmerEvent.trip.beamLegs.collect {
      case leg if leg.mode == BeamMode.CAR || leg.mode == BeamMode.CAV =>
        beamServices.tollCalculator.calcTollByLinkIds(leg.travelPath)
    }.sum
    val legIdx = currentActivityIndex * 2 + 1
    val plannedLeg =
      if (legIdx >= 0 && legIdx < matsimPlan.getPlanElements.size()) {
        matsimPlan.getPlanElements.get(legIdx) match {
          case leg: Leg => Some(leg)
          case _        => None
        }
      } else None
    val (pathTypeOverride, bridgeTollInCents, valueTollInCents) =
      PersonAgent.resolveActivitySimTollAttribution(
        enforceActivitySimTollChoice =
          beamServices.beamConfig.beam.agentsim.agents.modalBehaviors.enforceActivitySimTollChoice,
        plannedLeg = plannedLeg,
        tripClassifier = odSkimmerEvent.trip.tripClassifier,
        tollInDollars = tollInDollars
      )
    val asSkimmerEvent = ActivitySimSkimmerEvent(
      origin,
      destination,
      odSkimmerEvent.eventTime,
      odSkimmerEvent.trip,
      odSkimmerEvent.generalizedTimeInHours,
      odSkimmerEvent.generalizedCost,
      odSkimmerEvent.energyConsumption,
      beamServices.beamConfig.beam.router.skim.activity_sim_skimmer.name,
      pathTypeOverride = pathTypeOverride,
      bridgeTollInCents = bridgeTollInCents,
      valueTollInCents = valueTollInCents
    )
    eventsManager.processEvent(asSkimmerEvent)
  }

  /**
    * Generates skim data for the finished trip.
    * @param tick The current tick
    * @param trip The accomplished trip
    * @param failedTrip indicaytes if the trips is failed
    * @param currentActivityIndex the index of activity where this trip starts from
    * @param currentActivity the activity where this trip started from
    * @param nextActivity the next activity
    */
  def generateSkimData(
    tick: Int,
    trip: EmbodiedBeamTrip,
    failedTrip: Boolean,
    currentActivityIndex: Int,
    currentActivity: Activity,
    nextActivity: Option[Activity]
  ): Unit = {
    val correctedTrip = correctTripEndTime(trip, tick, body.id, body.beamVehicleType.id)
    val generalizedTime = modeChoiceCalculator.getGeneralizedTimeOfTrip(correctedTrip, Some(attributes), nextActivity)
    val generalizedCost = modeChoiceCalculator.getNonTimeCost(correctedTrip) + attributes.getVOT(generalizedTime)
    val maybePayloadWeightInKg = getPayloadDataFromPlan(currentActivityIndex).map(_._2)

    if (maybePayloadWeightInKg.isDefined && correctedTrip.tripClassifier != BeamMode.CAR) {
      logger.error(
        "Wrong trip classifier ({}) for freight {}. MatsimPlan: {}, {}",
        correctedTrip.tripClassifier,
        id,
        matsimPlan,
        matsimPlan.getPlanElements
      )
    }
    // Correct the trip to deal with ride hail / disruptions and then register to skimmer
    val (odSkimmerEvent, _, _) = ODSkimmerEvent.forTaz(
      tick,
      beamServices,
      mode = if (maybePayloadWeightInKg.isDefined) BeamMode.FREIGHT else trip.tripClassifier,
      correctedTrip,
      generalizedTime,
      generalizedCost,
      maybePayloadWeightInKg,
      curFuelConsumed.totalEnergyConsumed,
      failedTrip
    )
    eventsManager.processEvent(odSkimmerEvent)
    if (beamServices.beamConfig.beam.exchange.output.activity_sim_skimmer.exists(_.primary.enabled)) {
      processActivitySimSkimmerEvent(currentActivity, nextActivity, odSkimmerEvent, currentActivityIndex)
    }

    correctedTrip.legs.filter(x => x.beamLeg.mode == BeamMode.CAR || x.beamLeg.mode == BeamMode.CAV).foreach { carLeg =>
      eventsManager.processEvent(DriveTimeSkimmerEvent(tick, beamServices, carLeg))
    }
  }

  private def generateLegSkimData(
    tick: Int,
    accomplishedLegs: IndexedSeq[EmbodiedBeamLeg],
    currentActivityIndex: Int,
    nextActivity: Option[Activity]
  ): Unit = {
    if (accomplishedLegs.isEmpty)
      return

    val vehicleTypeIdOpt = Option(accomplishedLegs.last.beamVehicleTypeId) match {
      case None if accomplishedLegs.last.beamLeg.mode.isTransit =>
        //FIXME TransitVehicleInitializer can load more fine-grained transit vehicle types
        // using transitVehicleTypesByRouteFile parameter. We could use those vehicle types here
        Some(TransitVehicleInitializer.transitModeToBeamVehicleType(accomplishedLegs.last.beamLeg.mode))
      case None => None
      case some => some
    }
    val vehicleTypeOpt = for {
      vehicleTypeId <- vehicleTypeIdOpt
      vehicleType   <- beamScenario.vehicleTypes.get(vehicleTypeId)
    } yield vehicleType
    if (vehicleTypeOpt.isEmpty)
      return
    val vehicleType = vehicleTypeOpt.get

    if (!beamServices.skims.odVehicleTypeSkimmer.vehicleCategoriesToGenerateSkim.contains(vehicleType.vehicleCategory))
      return
    val leg0 = accomplishedLegs
      .lift(accomplishedLegs.length - 2)
      .filter(_.beamVehicleId == accomplishedLegs.last.beamVehicleId)
      .toIndexedSeq
    val legs: IndexedSeq[EmbodiedBeamLeg] = leg0 :+ accomplishedLegs.last
    val trip = EmbodiedBeamTrip(legs)
    val generalizedTime = modeChoiceCalculator.getGeneralizedTimeOfTrip(trip, Some(attributes), nextActivity)
    val generalizedCost = modeChoiceCalculator.getNonTimeCost(trip) + attributes.getVOT(generalizedTime)
    val maybePayloadWeightInKg = getPayloadDataFromPlan(currentActivityIndex).map(_._2)
    val odVehicleTypeEvent = ODVehicleTypeSkimmerEvent(
      tick,
      beamServices,
      vehicleType,
      trip,
      generalizedTime,
      generalizedCost,
      maybePayloadWeightInKg,
      curFuelConsumed.totalEnergyConsumed
    )
    eventsManager.processEvent(odVehicleTypeEvent)
  }

  private def getPayloadDataFromPlan(startingActivityIndex: Int): Option[(IndexedSeq[Id[PayloadPlan]], Double)] = {
    if (
      !beamServices.beamConfig.beam.agentsim.agents.freight.enabled || !matsimPlan.getPerson.getId.toString
        .startsWith(FREIGHT_ID_PREFIX)
    ) {
      return None
    }
    val currentLegIndex = startingActivityIndex * 2 + 1
    if (currentLegIndex < matsimPlan.getPlanElements.size()) { // matsim plan may contain only activities
      val planElement: PlanElement = matsimPlan.getPlanElements.get(currentLegIndex)
      val payloadIds = Option(planElement.getAttributes.getAttribute(PAYLOAD_IDS)) match {
        case Some(attr) =>
          attr match {
            case str: String if str.nonEmpty =>
              parsePayloadIdsString(str).map(x => Id.create(x, classOf[PayloadPlan]))
            case vec: scala.collection.immutable.Vector[_] =>
              vec.map(_.toString).map(x => Id.create(x, classOf[PayloadPlan])).toIndexedSeq
            case list: java.util.List[_] =>
              import scala.jdk.CollectionConverters._
              list.asScala.map(_.toString).map(x => Id.create(x, classOf[PayloadPlan])).toIndexedSeq
            case _ => IndexedSeq.empty[Id[PayloadPlan]]
          }
        case _ => IndexedSeq.empty[Id[PayloadPlan]]
      }
      val payloadWeight =
        Option(planElement.getAttributes.getAttribute(PAYLOAD_WEIGHT_IN_KG)).flatMap(str =>
          Try(str.asInstanceOf[Double]).toOption.orElse(Try(str.toString.toDouble).toOption)
        )
      if (payloadIds.nonEmpty) Some(payloadIds, payloadWeight.getOrElse(0.0)) else None
    } else
      None
  }

  def getReplanningReasonFrom(data: BasePersonData, prefix: String): String = {
    data.currentTripMode
      .collect { case mode =>
        s"$prefix $mode"
      }
      .getOrElse(prefix)
  }

  private def parsePayloadIdsString(value: String): IndexedSeq[String] = {
    val trimmed = Option(value).map(_.trim).getOrElse("")
    if (trimmed.isEmpty) {
      IndexedSeq.empty
    } else {
      val withoutBrackets =
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) trimmed.substring(1, trimmed.length - 1).trim
        else trimmed
      if (withoutBrackets.isEmpty || withoutBrackets == "[]") {
        IndexedSeq.empty
      } else {
        withoutBrackets.split(',').map(_.trim).filter(s => s.nonEmpty && s != "[]").toIndexedSeq
      }
    }
  }

  /**
    * Looks up the enclosing parent tour's mode choice strategy if `tour` is a nested subtour.
    * A tour is considered a subtour if its origin activity is not a "home" activity and originates within an outer tour.
    * Freight agents are excluded because depot tours are independent and do not participate in subtour inheritance.
    */
  protected def getParentTourStrategy(
    tour: Tour
  ): Option[TourModeChoiceStrategy] = {
    if (this.id.toString.startsWith(FREIGHT_ID_PREFIX)) {
      None
    } else {
      tour.originActivity match {
        case Some(act) if !act.getType.equalsIgnoreCase("home") =>
          val parentTour = _experiencedBeamPlan.getTourContaining(act)
          if (parentTour != tour) {
            Some(_experiencedBeamPlan.getStrategy[TourModeChoiceStrategy](parentTour))
          } else {
            None
          }
        case _ =>
          None
      }
    }
  }

  /**
    * Looks up the enclosing parent tour strategy using the current tour resolved from `data`.
    * Note: In `PerformingActivity`, `currentTour(data)` resolves to the tour containing `currentActivity(data)`,
    * while in `ChoosingMode` and other states it resolves to the tour containing `nextActivity(data)`.
    */
  protected def getParentTourStrategy(
    data: BasePersonData
  ): Option[TourModeChoiceStrategy] = {
    getParentTourStrategy(currentTour(data))
  }

  /** Updates the enclosing parent tour's mode choice strategy if `tour` is a nested subtour. */
  protected def updateParentTourStrategy(
    tour: Tour,
    strategy: TourModeChoiceStrategy
  ): Unit = {
    if (!this.id.toString.startsWith(FREIGHT_ID_PREFIX)) {
      tour.originActivity match {
        case Some(act) if !act.getType.equalsIgnoreCase("home") =>
          val parentTour = _experiencedBeamPlan.getTourContaining(act)
          if (parentTour != tour) {
            _experiencedBeamPlan.putStrategy(parentTour, strategy)
          }
        case _ =>
      }
    }
  }

  /** Updates the enclosing parent tour strategy using the current tour resolved from `data`. */
  protected def updateParentTourStrategy(
    data: BasePersonData,
    strategy: TourModeChoiceStrategy
  ): Unit = {
    updateParentTourStrategy(currentTour(data), strategy)
  }

  protected def getCurrentTourStrategy(
    data: BasePersonData
  ): TourModeChoiceStrategy = {
    nextActivity(data)
      .map(_experiencedBeamPlan.getTourStrategy[TourModeChoiceStrategy](_))
      .getOrElse(TourModeChoiceStrategy())
  }

  private def handleSuccessfulTransitReservation(
    triggersToSchedule: Vector[ScheduleTrigger]
  ): FSM.State[BeamAgentState, PersonData] = {
    val (tick, triggerId) = releaseTickAndTriggerId()
    log.debug("releasing tick {} and scheduling triggers from reservation responses: {}", tick, triggersToSchedule)
    scheduler ! CompletionNotice(triggerId, triggersToSchedule)
    goto(Waiting)
  }

  private def handleBoardOrAlightOutOfPlace: State = {
    stash
    stay
  }

  val myUnhandled: StateFunction = {
    case Event(BeamAgentSchedulerTimer, _) =>
      // Put a breakpoint here to see an internal state of the actor
      log.debug(s"Received message from ${sender()}")
      stay
    case Event(IllegalTriggerGoToError(reason), _) =>
      stop(Failure(reason))
    case Event(Status.Failure(reason), _) =>
      stop(Failure(reason))
    case Event(StateTimeout, _) =>
      log.error("Events leading up to this point:\n\t" + getLog.mkString("\n\t"))
      stop(
        Failure(
          "Timeout - this probably means this agent was not getting a reply it was expecting."
        )
      )
    case Event(Finish, _) =>
      if (stateName == Moving) {
        log.warning(s"$id is still travelling at end of simulation.")
        log.warning(s"$id events leading up to this point:\n\t${getLog.mkString("\n\t")}")
      } else if (stateName == PerformingActivity) {
        logger.debug(s"$id is performing Activity at end of simulation")
        logger.warn("Performing Activity at end of simulation")
      } else {
        logger.debug(s"$id has received Finish while in state: $stateName, personId: $id")
      }
      stop
    case Event(TriggerWithId(_: BoardVehicleTrigger, _), _: ChoosesModeData) =>
      handleBoardOrAlightOutOfPlace
    case Event(TriggerWithId(_: AlightVehicleTrigger, _), _: ChoosesModeData) =>
      handleBoardOrAlightOutOfPlace
    case Event(
          TriggerWithId(BoardVehicleTrigger(_, vehicleId, _), triggerId),
          data: BasePersonData
        ) if data.currentVehicle.headOption.contains(vehicleId) =>
      log.debug("Person {} in state {} received Board for vehicle that he is already on, ignoring...", id, stateName)
      stay() replying CompletionNotice(triggerId, Vector())
    case Event(TriggerWithId(_: BoardVehicleTrigger, _), _: BasePersonData) =>
      handleBoardOrAlightOutOfPlace
    case Event(TriggerWithId(_: AlightVehicleTrigger, _), _: BasePersonData) =>
      handleBoardOrAlightOutOfPlace
    case Event(_: NotifyVehicleIdle, _) =>
      stay()
    case Event(TriggerWithId(_: RideHailResponseTrigger, triggerId), _) =>
      stay() replying CompletionNotice(triggerId)
    case ev @ Event(_: RideHailResponse, _) =>
      stop(Failure(s"Unexpected RideHailResponse from ${sender()}: $ev"))
    case Event(_: ParkingInquiryResponse, _) =>
      stop(Failure("Unexpected ParkingInquiryResponse"))
    case ev @ Event(_: StartingRefuelSession, _) =>
      log.debug("myUnhandled.StartingRefuelSession: {}", ev)
      stay()
    case ev @ Event(_: UnhandledVehicle, _) =>
      log.error("myUnhandled.UnhandledVehicle: {}", ev)
      stay()
    case ev @ Event(_: WaitingToCharge, _) =>
      log.debug("myUnhandled.WaitingInLine: {}", ev)
      stay()
    case ev @ Event(_: EndingRefuelSession, _) =>
      log.debug("myUnhandled.EndingRefuelSession: {}", ev)
      stay()
    case Event(e, s) =>
      log.warning("received unhandled request {} in state {}/{}", e, stateName, s)
      stay()
  }

  whenUnhandled(drivingBehavior.orElse(myUnhandled))

  override def logPrefix(): String = s"PersonAgent:$id "
}
