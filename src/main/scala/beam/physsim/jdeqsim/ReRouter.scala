package beam.physsim.jdeqsim

import scala.collection.mutable.ArrayBuffer
import scala.collection.JavaConverters._
import scala.util.Try
import beam.agentsim.agents.vehicles.{BeamVehicle, BeamVehicleType, VehicleCategory, VehicleManager}
import beam.agentsim.agents.vehicles.EnergyEconomyAttributes.Powertrain
import beam.agentsim.agents.vehicles.VehicleProtocol.StreetVehicle
import beam.agentsim.events.SpaceTime
import beam.agentsim.infrastructure.parking.ParkingZone
import beam.router.BeamRouter.IntermodalUse._
import beam.router.BeamRouter.{RoutingRequest, RoutingResponse}
import beam.router.Modes.BeamMode.CAR
import beam.router.TollChoice
import beam.router.r5.{R5Parameters, R5Wrapper}
import beam.sim.BeamServices
import beam.sim.population.AttributesOfIndividual
import beam.utils.{ProfilingUtils, Statistics}
import com.google.common.util.concurrent.ThreadFactoryBuilder
import com.typesafe.scalalogging.StrictLogging
import org.matsim.api.core.v01.{Coord, Id}
import org.matsim.api.core.v01.population.{Leg, Person, Population}
import org.matsim.core.population.routes.{NetworkRoute, RouteUtils}
import org.matsim.core.router.util.TravelTime

import java.util.concurrent.Executors
import scala.concurrent.duration.Duration
import scala.concurrent.{Await, ExecutionContext, Future}

class ReRouter(val workerParams: R5Parameters, val beamServices: BeamServices) extends StrictLogging {
  private val reroutedByMultiJdeqSimAttribute = "rerouted_by_multi_jdeqsim"

  private val (_, carVehType: BeamVehicleType) = beamServices.beamScenario.vehicleTypes
    .collect { case (k, v) if v.vehicleCategory == VehicleCategory.Car => (k, v) }
    .maxBy(_._2.sampleProbabilityWithinCategory)

  def reroutePeople(travelTime: TravelTime, toReroute: Vector[Person]): Statistics = {
    if (toReroute.nonEmpty) {
      val personToRoutes = toReroute.flatMap(_.getPlans.asScala.toVector).map { plan =>
        val route = plan.getPlanElements.asScala.zipWithIndex.collect {
          case (leg: Leg, idx: Int) if leg.getMode.equalsIgnoreCase("car") =>
            ElementIndexToLeg(idx, leg)
        }.toVector
        plan.getPerson -> route
      }
      val result = getNewRoutes(toReroute, personToRoutes, travelTime)
      val oldTravelTimes = new ArrayBuffer[Double]()
      val newTravelTimes = new ArrayBuffer[Double]()
      ProfilingUtils.timed(s"Update routes for ${toReroute.size} people", x => logger.info(x)) {
        updatePlans(oldTravelTimes, newTravelTimes, result)
        // We're assuming this should go down
        logger.info(
          s"Old total travel time for rerouted people: ${Statistics(oldTravelTimes.map(x => x / 60).toArray)}"
        )
        logger.info(
          s"New total travel time for rerouted people: ${Statistics(newTravelTimes.map(x => x / 60).toArray)}"
        )
      }
      Statistics(newTravelTimes.map(x => x / 60).toArray)
    } else
      Statistics(Array.empty[Double])
  }

  private def updatePlans(
    newTravelTimes: ArrayBuffer[Double],
    oldTravelTimes: ArrayBuffer[Double],
    result: Seq[(Person, Vector[ElementIndexToRoutingResponse])]
  ): Unit = {
    result.foreach { case (person, xs) =>
      val elems = person.getSelectedPlan.getPlanElements.asScala
      xs.foreach { case ElementIndexToRoutingResponse(index, maybeResp) =>
        elems(index) match {
          case leg: Leg =>
            maybeResp.fold(
              ex => logger.error(s"Can't compute the route: ${ex.getMessage}", ex),
              (resp: RoutingResponse) => {
                resp.itineraries.headOption.flatMap(_.legs.headOption.map(_.beamLeg)) match {
                  case Some(beamLeg) =>
                    oldTravelTimes += Option(leg.getAttributes.getAttribute("travel_time"))
                      .map { attr =>
                        Try(attr.toString.toDouble).getOrElse {
                          logger.error(
                            s"Invalid travel_time attribute value: $attr for person ${person.getId}. Using 0.0 as default."
                          )
                          0.0
                        }
                      }
                      .getOrElse {
                        logger.error(
                          s"travel_time attribute not found in leg $leg for person ${person.getId}. Using 0.0 as default."
                        )
                        0.0
                      }

                    newTravelTimes += beamLeg.duration.toDouble

                    val javaLinkIds = beamLeg.travelPath.linkIds
                      .map(beamServices.networkHelper.getLinkUnsafe)
                      .map(_.getId)
                      .toList
                      .asJava
                    val newRoute = RouteUtils
                      .createNetworkRoute(javaLinkIds, beamServices.matsimServices.getScenario.getNetwork)
                    leg.setRoute(newRoute)
                    leg.setDepartureTime(beamLeg.startTime)
                    leg.setTravelTime(0)
                    leg.getAttributes.putAttribute("travel_time", beamLeg.duration)
                    leg.getAttributes.putAttribute("departure_time", beamLeg.startTime)
                    leg.getAttributes.putAttribute(reroutedByMultiJdeqSimAttribute, true)
                  case _ =>
                }
              }
            )
          case other => throw new IllegalStateException(s"Did not expect to see type ${other.getClass}: $other")
        }
      }
    }
  }

  private def getNewRoutes(
    toReroute: Vector[Person],
    personToRoutes: Vector[(Person, Vector[ElementIndexToLeg])],
    travelTime: TravelTime
  ): Seq[(Person, Vector[ElementIndexToRoutingResponse])] = {
    val numWorkers =
      math.max(1, math.min(personToRoutes.size, Runtime.getRuntime.availableProcessors() - 2))
    val executor = Executors.newFixedThreadPool(
      numWorkers,
      new ThreadFactoryBuilder().setDaemon(true).setNameFormat("jdeqsim-reroute-worker-%d").build()
    )
    implicit val executionContext: ExecutionContext = ExecutionContext.fromExecutorService(executor)
    try {
      val buckets = Array.fill(numWorkers)(ArrayBuffer.empty[(Person, Vector[ElementIndexToLeg])])
      personToRoutes.zipWithIndex.foreach { case (personAndRoutes, idx) =>
        buckets(idx % numWorkers) += personAndRoutes
      }

      ProfilingUtils.timed(
        s"Get new routes for ${toReroute.size} people with $numWorkers workers",
        x => logger.info(x)
      ) {
        val workerFutures = buckets.toVector.filter(_.nonEmpty).map { chunk =>
          Future {
            val r5Wrapper = new R5Wrapper(workerParams, travelTime, 0)
            chunk.map { case (person, xs) =>
              reroute(r5Wrapper, person, xs)
            }.toVector
          }
        }
        Await.result(Future.sequence(workerFutures), Duration.Inf).flatten
      }
    } finally {
      executor.shutdown()
    }
  }

  def printRouteStats(str: String, population: Population): RerouteStats = {
    val routes = population.getPersons.values.asScala.flatMap { person =>
      person.getSelectedPlan.getPlanElements.asScala.collect {
        case leg: Leg if Option(leg.getRoute).nonEmpty && leg.getRoute.isInstanceOf[NetworkRoute] =>
          leg.getRoute.asInstanceOf[NetworkRoute]
      }
    }
    val totalRouteLen = routes.map { route =>
      // route.getLinkIds does not contain start and end links, so we should compute them separately
      val startAndEndLen = beamServices.networkHelper
        .getLinkUnsafe(route.getStartLinkId.toString.toInt)
        .getLength + beamServices.networkHelper.getLinkUnsafe(route.getEndLinkId.toString.toInt).getLength
      val linkLength = route.getLinkIds.asScala.foldLeft(0.0) { case (acc, curr) =>
        acc + beamServices.networkHelper.getLinkUnsafe(curr.toString.toInt).getLength
      }
      startAndEndLen + linkLength
    }.sum

    val totalLinkCount = routes.map { route =>
      val constantToCompensateRouteAbsenceOfStartAndEndLinks = 2
      constantToCompensateRouteAbsenceOfStartAndEndLinks + route.getLinkIds.size()
    }.sum

    val avgRouteLen = totalRouteLen / routes.size
    val avgLinkCount = totalLinkCount / routes.size
    logger.info(s"""$str.
                   |Number of routes: ${routes.size}
                   |Total route length: $totalRouteLen
                   |Avg route length: $avgRouteLen
                   |Total link count: $totalLinkCount
                   |Avg link count: $avgLinkCount""".stripMargin)
    RerouteStats(routes.size, totalRouteLen, totalLinkCount)
  }

  private def reroute(
    r5: R5Wrapper,
    person: Person,
    elemIdxToRoute: Vector[ElementIndexToLeg]
  ): (Person, Vector[ElementIndexToRoutingResponse]) = {
    val car = new BeamVehicle(
      BeamVehicle.createId(person.getId, Some("car")),
      new Powertrain(carVehType.primaryFuelConsumptionInJoulePerMeter),
      carVehType
    )

    val idxToResponse = elemIdxToRoute.map { case ElementIndexToLeg(idx, leg) =>
      val route = leg.getRoute
      // Do we need to snap it to R5 edge?
      val startCoord = getR5UtmCoord(route.getStartLinkId.toString.toInt)
      val endCoord = getR5UtmCoord(route.getEndLinkId.toString.toInt)

      val departTime = leg.getDepartureTime.orElse(beam.UNDEFINED_TIME).toInt
      val currentPointUTM = SpaceTime(startCoord, departTime)
      val carStreetVeh =
        StreetVehicle(
          car.id,
          car.beamVehicleType.id,
          currentPointUTM,
          CAR,
          asDriver = true,
          needsToCalculateCost = true
        )
      val streetVehicles = Vector(carStreetVeh)
      val maybeAttributes: Option[AttributesOfIndividual] =
        Option(person.getCustomAttributes.get("beam-attributes").asInstanceOf[AttributesOfIndividual])
      val routingRequest = ReRouter.buildRoutingRequest(
        originUTM = startCoord,
        destinationUTM = endCoord,
        departureTime = departTime,
        personId = person.getId,
        streetVehicles = streetVehicles,
        attributesOfIndividual = maybeAttributes,
        leg = leg,
        enforceActivitySimTollChoice =
          beamServices.beamConfig.beam.agentsim.agents.modalBehaviors.enforceActivitySimTollChoice
      )
      val maybeRoutingResponse = Try(r5.calcRoute(routingRequest))
      ElementIndexToRoutingResponse(idx, maybeRoutingResponse)
    }
    person -> idxToResponse
  }

  private def getR5UtmCoord(linkId: Int): Coord = {
    val r5EdgeCoord = beamServices.geo.coordOfR5Edge(beamServices.beamScenario.transportNetwork.streetLayer, linkId)
    beamServices.geo.wgs2Utm(r5EdgeCoord)
  }
}

object ReRouter {
  private[jdeqsim] def resolveTollChoice(leg: Leg, enforceActivitySimTollChoice: Boolean): Option[TollChoice] =
    if (enforceActivitySimTollChoice) TollChoice.fromLeg(leg) else None

  private[jdeqsim] def buildRoutingRequest(
    originUTM: Coord,
    destinationUTM: Coord,
    departureTime: Int,
    personId: Id[Person],
    streetVehicles: Vector[StreetVehicle],
    attributesOfIndividual: Option[AttributesOfIndividual],
    leg: Leg,
    enforceActivitySimTollChoice: Boolean
  ): RoutingRequest =
    RoutingRequest(
      originUTM = originUTM,
      destinationUTM = destinationUTM,
      departureTime = departureTime,
      withTransit = false,
      personId = Some(personId),
      streetVehicles = streetVehicles,
      attributesOfIndividual = attributesOfIndividual,
      streetVehiclesUseIntermodalUse = Access,
      triggerId = -1,
      tollChoice = resolveTollChoice(leg, enforceActivitySimTollChoice)
    )
}
