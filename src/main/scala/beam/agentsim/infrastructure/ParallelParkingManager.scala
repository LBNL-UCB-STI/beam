package beam.agentsim.infrastructure

import beam.agentsim.Resource.ReleaseParkingStall
import beam.agentsim.infrastructure.ParallelParkingManager.{geometryFactory, ParkingCluster, Worker}
import beam.agentsim.infrastructure.parking.{ParkingNetwork, ParkingZone, ParkingZoneId}
import beam.agentsim.infrastructure.taz.{TAZ, TAZTreeMap}
import beam.sim.common.GeoUtils.toJtsCoordinate
import beam.sim.config.BeamConfig
import beam.utils.metrics.SimpleCounter
import com.typesafe.scalalogging.LazyLogging
import de.lmu.ifi.dbs.elki.algorithm.clustering.kmeans.KMeansElkan
import de.lmu.ifi.dbs.elki.algorithm.clustering.kmeans.initialization.RandomUniformGeneratedInitialMeans
import de.lmu.ifi.dbs.elki.data.`type`.TypeUtil
import de.lmu.ifi.dbs.elki.data.{DoubleVector, NumberVector}
import de.lmu.ifi.dbs.elki.database.StaticArrayDatabase
import de.lmu.ifi.dbs.elki.database.ids.DBIDIter
import de.lmu.ifi.dbs.elki.database.relation.Relation
import de.lmu.ifi.dbs.elki.datasource.ArrayAdapterDatabaseConnection
import de.lmu.ifi.dbs.elki.distance.distancefunction.minkowski.SquaredEuclideanDistanceFunction
import de.lmu.ifi.dbs.elki.utilities.random.RandomFactory
import org.locationtech.jts.algorithm.ConvexHull
import org.locationtech.jts.geom.prep.{PreparedGeometry, PreparedGeometryFactory}
import org.locationtech.jts.geom.{Coordinate, Envelope, GeometryFactory}
import org.matsim.api.core.v01.network.Link
import org.matsim.api.core.v01.{Coord, Id}

import scala.collection.JavaConverters._
import scala.collection.mutable.ArrayBuffer

/**
  * @author Dmitry Openkov
  */
class ParallelParkingManager(
  parkingZones: Map[Id[ParkingZoneId], ParkingZone],
  tazTreeMap: TAZTreeMap,
  clusters: Vector[ParkingCluster],
  distanceFunction: (Coord, Coord) => Double,
  boundingBox: Envelope,
  searchRadiusConfig: BeamConfig.Beam.Agentsim.Agents.Parking.Search.Params,
  fractionOfSameTypeZones: Double,
  minNumberOfSameTypeZones: Int,
  seed: Int,
  mnlParkingConfig: BeamConfig.Beam.Agentsim.Agents.Parking.MultinomialLogit,
  estimatedMinParkingDurationInSeconds: Double
) extends ParkingNetwork(parkingZones) {

  override protected val searchFunctions: Option[InfrastructureFunctions] = None

  protected val workers: Vector[Worker] = clusters.zipWithIndex.map { case (cluster, _) =>
    createWorker(cluster)
  }

  protected val emergencyWorker: Worker = createWorker(
    ParkingCluster(
      Vector.empty,
      new Coord(Double.PositiveInfinity, Double.PositiveInfinity),
      new PreparedGeometryFactory()
        .create(geometryFactory.createPoint(new Coordinate(Double.PositiveInfinity, Double.PositiveInfinity))),
      "emergencyCluster",
      Map.empty[Id[Link], Link]
    )
  )

  private val tazToWorker: Map[Id[_], Worker] =
    mapTazToWorker(workers) + (TAZ.EmergencyTAZId -> emergencyWorker) + (TAZ.DefaultTAZId -> emergencyWorker)

  private val workersByTaz: Map[Id[TAZ], Vector[Worker]] =
    workers
      .flatMap(worker => worker.cluster.tazes.view.map(_.tazId -> worker))
      .groupBy(_._1)
      .map { case (tazId, pairs) => tazId -> pairs.map(_._2) }

  // Tracks which worker claimed each finite parking zone using reference equality (`eq`) so releases restore
  // capacity to the claiming worker's zoneCollections without triggering structural Worker hashing.
  private final class ZoneClaims(var primary: Worker, var primaryCount: Int = 1) {
    private var others: ArrayBuffer[(Worker, Int)] = _

    def add(worker: Worker): Unit = {
      if (primary eq worker) {
        primaryCount += 1
      } else if (primaryCount == 0) {
        primary = worker
        primaryCount = 1
      } else {
        if (others == null) others = ArrayBuffer.empty[(Worker, Int)]
        val idx = others.indexWhere(_._1 eq worker)
        if (idx >= 0) {
          val (w, count) = others(idx)
          others(idx) = (w, count + 1)
        } else {
          others += ((worker, 1))
        }
      }
    }

    def take(): Worker = {
      val worker = primary
      primaryCount -= 1
      if (primaryCount <= 0) {
        if (others != null && others.nonEmpty) {
          val (nextWorker, nextCount) = others.remove(others.length - 1)
          if (others.isEmpty) others = null
          primary = nextWorker
          primaryCount = nextCount
        } else {
          primary = null
        }
      }
      worker
    }

    def isEmpty: Boolean = primaryCount <= 0 && (others == null || others.isEmpty)
  }

  private val claimsLock = new Object()

  private val claimsByZone = scala.collection.mutable.HashMap.empty[Id[ParkingZoneId], ZoneClaims]

  private def recordClaim(zoneId: Id[ParkingZoneId], worker: Worker): Unit = claimsLock.synchronized {
    claimsByZone.get(zoneId) match {
      case Some(claims) => claims.add(worker)
      case None         => claimsByZone.put(zoneId, new ZoneClaims(worker))
    }
  }

  private def takeClaimingWorker(zoneId: Id[ParkingZoneId]): Option[Worker] = claimsLock.synchronized {
    claimsByZone.get(zoneId).map { claims =>
      val worker = claims.take()
      if (claims.isEmpty) claimsByZone.remove(zoneId)
      worker
    }
  }

  private def syncSiblingZoneCollections(
    zoneId: Id[ParkingZoneId],
    originWorker: Worker,
    syncAction: (ParkingNetwork, ParkingZone) => Unit
  ): Unit = {
    parkingZones.get(zoneId).foreach { zone =>
      val siblings = workersByTaz.getOrElse(zone.tazId, Vector.empty)
      if (siblings.size > 1) {
        siblings.foreach { sibling =>
          if (sibling ne originWorker) syncAction(sibling.actor, zone)
        }
      }
    }
  }

  protected def createWorker(cluster: ParkingCluster): Worker = {
    val subTazTreeMap = TAZTreeMap(
      cluster.tazes,
      scenarioCRS = tazTreeMap.scenarioCRS,
      links = cluster.links,
      enableLinkBasedSearch = searchRadiusConfig.enableLinkBasedSearch
    )
    val parkingNetwork = ZonalParkingManager(
      parkingZones,
      subTazTreeMap,
      distanceFunction,
      boundingBox,
      searchRadiusConfig,
      fractionOfSameTypeZones,
      minNumberOfSameTypeZones,
      seed,
      mnlParkingConfig,
      estimatedMinParkingDurationInSeconds
    )
    Worker(parkingNetwork, cluster)
  }

  /**
    * @param inquiry ParkingInquiry
    * @param parallelizationCounterOption Option[SimpleCounter]
    *  @return
    */
  override def processParkingInquiry(
    inquiry: ParkingInquiry,
    parallelizationCounterOption: Option[SimpleCounter] = None
  ): ParkingInquiryResponse = {
    parallelizationCounterOption.map(_.count("all"))
    val foundCluster = workers.find { w =>
      val point = ParallelParkingManager.geometryFactory.createPoint(inquiry.destinationUtm.loc)
      w.cluster.convexHull.contains(point)
    }
    val worker = foundCluster.orElse(tazToWorker.get(findTazId(inquiry))).get
    parallelizationCounterOption.map(_.count(worker.cluster.presentation))
    val (response, claimed) = worker.actor.processParkingInquiryAndClaimStatus(inquiry)
    val zoneId = response.stall.parkingZoneId
    if (claimed && !ParkingZone.isInfiniteParkingZone(zoneId)) {
      recordClaim(zoneId, worker)
      syncSiblingZoneCollections(zoneId, worker, _.syncClaimedZone(_))
    }
    response
  }

  /**
    * @param release ReleaseParkingStall
    *  @return
    */
  override def processReleaseParkingStall(release: ReleaseParkingStall): Boolean = {
    val tazId = release.stall.tazId
    val parkingZoneId = release.stall.parkingZoneId
    if (ParkingZone.isInfiniteParkingZone(parkingZoneId)) {
      logger.debug("Releasing a stall in the default/emergency/obstructive zone")
      true
    } else {
      takeClaimingWorker(parkingZoneId).orElse(tazToWorker.get(tazId)) match {
        case Some(worker) =>
          val released = worker.actor.processReleaseParkingStall(release)
          if (released) {
            syncSiblingZoneCollections(parkingZoneId, worker, _.syncReleasedZone(_))
          }
          released
        case None =>
          logger.error(s"No TAZ with id $tazId, zone id = $parkingZoneId. Cannot release.")
          false
      }
    }
  }

  protected def findTazId(inquiry: ParkingInquiry): Id[TAZ] = {
    tazTreeMap.getTAZ(inquiry.destinationUtm.loc.getX, inquiry.destinationUtm.loc.getY) match {
      case null => TAZ.EmergencyTAZId
      case taz  => taz.tazId
    }
  }

  protected def mapTazToWorker(clusters: Seq[Worker]): Map[Id[_], Worker] =
    clusters.flatMap { worker =>
      worker.cluster.tazes.view.map(_.tazId).map(_ -> worker)
    }.toMap
}

object ParallelParkingManager extends LazyLogging {
  private val geometryFactory = new GeometryFactory()

  /**
    * builds a ParallelParkingManager
    *
    * @return
    */
  def init(
    parkingZones: Map[Id[ParkingZoneId], ParkingZone],
    beamConfig: BeamConfig,
    tazTreeMap: TAZTreeMap,
    distanceFunction: (Coord, Coord) => Double,
    boundingBox: Envelope
  ): ParkingNetwork = {
    val seed = beamConfig.matsim.modules.global.randomSeed
    val numClusters =
      Math.min(tazTreeMap.tazQuadTree.size(), beamConfig.beam.agentsim.taz.parkingManager.parallel.numberOfClusters)
    init(
      parkingZones,
      beamConfig,
      tazTreeMap,
      distanceFunction,
      boundingBox,
      seed,
      numClusters
    )
  }

  def init(
    parkingZones: Map[Id[ParkingZoneId], ParkingZone],
    beamConfig: BeamConfig,
    tazTreeMap: TAZTreeMap,
    distanceFunction: (Coord, Coord) => Double,
    boundingBox: Envelope,
    seed: Int,
    numClusters: Int
  ): ParkingNetwork = {
    val clusters: Vector[ParkingCluster] =
      createClusters(tazTreeMap, parkingZones, numClusters, seed.toLong)
    new ParallelParkingManager(
      parkingZones,
      tazTreeMap,
      clusters,
      distanceFunction,
      boundingBox,
      beamConfig.beam.agentsim.agents.parking.search.params,
      beamConfig.beam.agentsim.agents.parking.fractionOfSameTypeZones,
      beamConfig.beam.agentsim.agents.parking.minNumberOfSameTypeZones,
      seed,
      beamConfig.beam.agentsim.agents.parking.multinomialLogit,
      beamConfig.beam.agentsim.agents.parking.estimatedMinParkingDurationInSeconds
    )
  }

  private[infrastructure] case class ParkingCluster(
    tazes: Vector[TAZ],
    mean: Coord,
    convexHull: PreparedGeometry,
    presentation: String,
    links: Map[Id[Link], Link]
  )

  protected case class Worker(actor: ParkingNetwork, cluster: ParkingCluster)

  private[infrastructure] def createClusters(
    tazTreeMap: TAZTreeMap,
    zones: Map[Id[ParkingZoneId], ParkingZone],
    numClusters: Int,
    seed: Long
  ): Vector[ParkingCluster] = {
    logger.info(s"creating clusters, tazTreeMap.size = ${tazTreeMap.tazQuadTree.size} zones.size = ${zones.size}")
    val pgf = new PreparedGeometryFactory
    if (tazTreeMap.tazQuadTree.size() == 0) {
      val polygonCoords = Array(
        new Coordinate(0, 0),
        new Coordinate(1, 0),
        new Coordinate(1, 1),
        new Coordinate(0, 1),
        new Coordinate(0, 0)
      )
      val polygon = geometryFactory.createPolygon(polygonCoords)
      Vector(
        ParkingCluster(
          tazTreeMap.getTAZs.toVector,
          new Coord(0.0, 0.0),
          pgf.create(polygon),
          "single-empty-cluster",
          collectLinksForTAZes(
            tazTreeMap,
            tazTreeMap.getTAZs.toVector,
            bufferDistanceInMeters = 10000
          )
        )
      )
    } else {
      val (emptyTAZes, db) = createDatabase(tazTreeMap, zones)
      val kmeans = new KMeansElkan[NumberVector](
        SquaredEuclideanDistanceFunction.STATIC,
        numClusters,
        2000,
        new RandomUniformGeneratedInitialMeans(RandomFactory.get(seed)),
        true
      )
      val result = kmeans.run(db)
      val clusters = result.getAllClusters.asScala.toVector.zipWithIndex.map { case (clu, idx) =>
        val rel = db.getRelation(TypeUtil.DOUBLE_VECTOR_FIELD)
        val labels: Relation[String] = db.getRelation(TypeUtil.STRING)
        val coords: ArrayBuffer[Coordinate] = new ArrayBuffer(clu.size())
        val clusterZones: ArrayBuffer[ParkingZone] = new ArrayBuffer(clu.size())
        val empty: ArrayBuffer[TAZ] = new ArrayBuffer[TAZ]()
        val iter: DBIDIter = clu.getIDs.iter()
        while (iter.valid()) {
          val o: DoubleVector = rel.get(iter)
          val id: String = labels.get(iter)
          if (id.startsWith("taz")) {
            empty += emptyTAZes(id.substring(3).toInt)
          } else {
            clusterZones += zones(ParkingZone.createId(id))
          }
          coords += new Coordinate(o.doubleValue(0), o.doubleValue(1))
          iter.advance()
        }
        val dCoords = coords.distinct
        if (dCoords.size == 1) {
          //means a single point which is not allowed by ConvexHull
          val center = coords(0)
          dCoords(0) = new Coordinate(center.x - .1, center.y - .1)
          dCoords += new Coordinate(center.x + .1, center.y - .1)
          dCoords += new Coordinate(center.x + .1, center.y + .1)
          dCoords += new Coordinate(center.x - .1, center.y + .1)
        }
        val ch = new ConvexHull(dCoords.toArray, geometryFactory).getConvexHull
        val convexHull = pgf.create(ch)
        val tazes = clusterZones
          .map(_.tazId)
          .distinct
          .map(tazTreeMap.getTAZ(_).get) ++ empty
        val centroid = ch.getCentroid
        val clusterMeanStr = String.format("(%.2f, %.2f)", Double.box(centroid.getX), Double.box(centroid.getY))

        // Collect all links within the TAZes of this cluster
        val clusterLinks = collectLinksForTAZes(
          tazTreeMap,
          tazes.toVector,
          bufferDistanceInMeters = 100000
        )

        ParkingCluster(
          tazes.toVector,
          new Coord(clu.getModel.getMean),
          convexHull,
          s"$idx-$clusterMeanStr",
          clusterLinks
        )
      }
      logger.info(s"Done clustering: ${clusters.size}")
      logger.info(s"TAZ distribution: ${clusters.map(_.tazes.size).mkString(", ")}")
      clusters
    }
  }

  /**
    * Collects links by intersecting with a buffered geometry created from TAZes.
    * Two approaches based on availability of TAZ geometries:
    *
    * With Geometry:
    *   - Fuses all TAZ geometries into one
    *   - Creates a buffer around the fused geometry
    *   - Intersects buffered geometry with link geometries
    *
    * Without Geometry:
    *   - Calculates center of all TAZes
    *   - Sums up all TAZ areas
    *   - Creates a circular geometry at center: radius = sqrt(summedArea / π)
    *   - Creates a buffer around the circular geometry
    *   - Intersects buffered geometry with link geometries
    *
    * @param tazTreeMap the TAZ tree map containing link mappings
    * @param tazes sequence of TAZes to create search geometry from
    * @param bufferDistanceInMeters buffer distance around the created geometry (default 0)
    * @return Map of links that intersect with the buffered TAZ geometry
    */
  private def collectLinksForTAZes(
    tazTreeMap: TAZTreeMap,
    tazes: Iterable[TAZ],
    bufferDistanceInMeters: Double
  ): Map[Id[Link], Link] = {
    val tazesVector = tazes.toVector

    val allLinks = tazTreeMap.searchQuadTree.get.links
    if (tazesVector.isEmpty || allLinks.isEmpty)
      return Map.empty[Id[Link], Link]

    val geometryFactory = new org.locationtech.jts.geom.GeometryFactory()

    // Determine if any TAZ has geometry
    val hasGeometry = tazesVector.exists(_.geometry.nonEmpty)

    val searchGeometry: org.locationtech.jts.geom.Geometry = if (hasGeometry) {
      val geometriesToFuse = tazesVector.flatMap(_.geometry)

      if (geometriesToFuse.nonEmpty) {
        val fusedGeometry = if (geometriesToFuse.length == 1) {
          geometriesToFuse.head
        } else {
          // Use unary union to merge all geometries
          val geomArray = geometriesToFuse.toArray
          val multiGeom = geometryFactory.createGeometryCollection(geomArray)
          multiGeom.union()
        }

        // Add buffer to fused geometry
        fusedGeometry.buffer(bufferDistanceInMeters)
      } else createCircularGeometry(tazesVector, geometryFactory, bufferDistanceInMeters)
    } else createCircularGeometry(tazesVector, geometryFactory, bufferDistanceInMeters)

    // Use PreparedGeometry for more efficient intersection testing
    val preparedSearchGeometry = new org.locationtech.jts.geom.prep.PreparedGeometryFactory().create(searchGeometry)

    val linksMap = allLinks.flatMap { case (linkId, link) =>
      try {
        val linkGeometry = getLinkGeometry(link, geometryFactory)
        if (preparedSearchGeometry.intersects(linkGeometry)) {
          Some(linkId -> link)
        } else {
          None
        }
      } catch {
        case e: Exception =>
          logger.debug(s"Skipping link $linkId due to geometry issue: ${e.getMessage}")
          None
      }
    }

    linksMap
  }

  /**
    * Helper: Creates a circular geometry at the center of TAZes with radius from summed area
    */
  private def createCircularGeometry(
    tazesVector: Vector[TAZ],
    geometryFactory: org.locationtech.jts.geom.GeometryFactory,
    bufferDistanceInMeters: Double
  ): org.locationtech.jts.geom.Geometry = {
    // Calculate center of all TAZes
    var centerX = 0.0
    var centerY = 0.0
    var totalArea = 0.0

    tazesVector.foreach { taz =>
      centerX += taz.coord.getX
      centerY += taz.coord.getY
      totalArea += taz.areaInSquareMeters
    }

    centerX /= tazesVector.size
    centerY /= tazesVector.size

    // Calculate radius from summed area: radius = sqrt(area / π)
    val radius = if (totalArea > 0) {
      Math.sqrt(totalArea / Math.PI)
    } else {
      100.0 // Default fallback radius if no area available
    }

    // Create circular geometry at center with calculated radius
    val centerCoord = new org.locationtech.jts.geom.Coordinate(centerX, centerY)
    val circle = geometryFactory.createPoint(centerCoord).buffer(radius)

    // Add buffer to circle
    if (bufferDistanceInMeters > 0.0) {
      circle.buffer(bufferDistanceInMeters)
    } else {
      circle
    }
  }

  /**
    * Helper: Constructs LineString geometry from a link using its from and to nodes
    */
  private def getLinkGeometry(
    link: org.matsim.api.core.v01.network.Link,
    geometryFactory: org.locationtech.jts.geom.GeometryFactory
  ): org.locationtech.jts.geom.Geometry = {
    val fromCoord = link.getFromNode.getCoord
    val toCoord = link.getToNode.getCoord

    val coords = Array(
      new org.locationtech.jts.geom.Coordinate(fromCoord.getX, fromCoord.getY),
      new org.locationtech.jts.geom.Coordinate(toCoord.getX, toCoord.getY)
    )

    geometryFactory.createLineString(coords)
  }

  /**
    * Creates database from parking zones and empty TAZes
    * @param tazTreeMap TAZTreeMap
    * @param zones Map[Id[ParkingZoneId], ParkingZone]
    * @return
    */
  private def createDatabase(
    tazTreeMap: TAZTreeMap,
    zones: Map[Id[ParkingZoneId], ParkingZone]
  ): (Array[TAZ], StaticArrayDatabase) = {
    case class ZoneInfo(coord: Coord, label: String)
    val zoneInfos = {
      zones.flatMap { case (_, zone) =>
        tazTreeMap
          .getTAZ(zone.tazId)
          .map(taz => ZoneInfo(taz.coord, zone.parkingZoneId.toString))
      }
    }
    val emptyTAZes = (tazTreeMap.getTAZs.toSet -- zones.flatMap(zone => tazTreeMap.getTAZ(zone._2.tazId)).toSet).toArray
    val virtualZones = emptyTAZes.zipWithIndex.map { case (taz, idx) =>
      ZoneInfo(taz.coord, s"taz$idx")
    }
    val allZones = zoneInfos ++ virtualZones

    val data = allZones.map(zi => Array(zi.coord.getX, zi.coord.getY)).toArray
    val labels: Array[String] = allZones.map(_.label).toArray
    val dbc = new ArrayAdapterDatabaseConnection(data, labels)
    val db = new StaticArrayDatabase(dbc, null)
    db.initialize()
    (emptyTAZes, db)
  }

}
