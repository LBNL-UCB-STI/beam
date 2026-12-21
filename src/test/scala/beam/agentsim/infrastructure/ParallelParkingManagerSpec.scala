package beam.agentsim.infrastructure

import akka.actor.ActorSystem
import akka.testkit.{ImplicitSender, TestKit}
import akka.util.Timeout
import beam.agentsim.Resource.ReleaseParkingStall
import beam.agentsim.agents.BeamvilleFixtures
import beam.agentsim.agents.vehicles.VehicleManager
import beam.agentsim.agents.vehicles.VehicleManager.ReservedFor
import beam.agentsim.events.SpaceTime
import beam.agentsim.infrastructure.ParkingInquiry.ParkingActivityType
import beam.agentsim.infrastructure.parking.PricingModel.FlatFee
import beam.agentsim.infrastructure.parking._
import beam.agentsim.infrastructure.taz.{SearchQuadTree, TAZ, TAZTreeMap}
import beam.sim.common.GeoUtilsImpl
import beam.sim.config.BeamConfig
import beam.utils.TestConfigUtils.testConfig
import com.typesafe.config.ConfigFactory
import org.locationtech.jts.geom.prep.PreparedGeometryFactory
import org.locationtech.jts.geom.{Coordinate, Envelope, GeometryFactory}
import org.matsim.api.core.v01.network.Link
import org.matsim.api.core.v01.{Coord, Id}
import org.matsim.core.utils.collections.QuadTree
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funspec.AnyFunSpecLike
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.TimeUnit
import scala.util.Random

class ParallelParkingManagerSpec
    extends TestKit(
      ActorSystem(
        "ParallelParkingManagerSpec",
        ConfigFactory
          .parseString("""akka.log-dead-letters = 10
        |akka.actor.debug.fsm = true
        |akka.loglevel = debug
        |akka.test.timefactor = 2""".stripMargin)
          .withFallback(testConfig("test/input/beamville/beam.conf").resolve())
      )
    )
    with AnyFunSpecLike
    with BeforeAndAfterAll
    with ImplicitSender
    with Matchers
    with BeamvilleFixtures {

  private implicit val timeout: Timeout = Timeout(60, TimeUnit.SECONDS)

  val randomSeed: Int = 0

  // a coordinate in the center of the UTM coordinate system
  val coordCenterOfUTM = new Coord(500000, 5000000)
  val centerSpaceTime = SpaceTime(coordCenterOfUTM, 0)

  val beamConfig: BeamConfig = BeamConfig(system.settings.config)
  val geo = new GeoUtilsImpl(beamConfig)

  describe("ParallelParkingManager with no parking") {
    it("should return a response with an emergency stall") {

      for {
        tazTreeMap <- ZonalParkingManagerSpec.mockTazTreeMap(
          coords = List((coordCenterOfUTM, 10000)),
          startAtId = 1,
          xMin = 167000,
          yMin = 0,
          xMax = 833000,
          yMax = 10000000,
          scenarioCRS = geo.localCRS
        ) // one TAZ at agent coordinate
        parkingManager = ParallelParkingManager.init(
          Map.empty[Id[ParkingZoneId], ParkingZone],
          beamConfig,
          tazTreeMap,
          geo.distUTMInMeters,
          boundingBox,
          randomSeed,
          8
        )
      } {

        val inquiry = ParkingInquiry.init(centerSpaceTime, "work", triggerId = 11)
        val envelope = new Envelope(
          inquiry.destinationUtm.loc.getX + 1000,
          inquiry.destinationUtm.loc.getX - 1000,
          inquiry.destinationUtm.loc.getY + 1000,
          inquiry.destinationUtm.loc.getY - 1000
        )
        val response = parkingManager.processParkingInquiry(inquiry)
        assert(response.triggerId == 11)
        assert(response.stall.tazId.toString == "emergency")
        assert(envelope.contains(response.stall.locationUTM.getX, response.stall.locationUTM.getY))
      }
    }
  }

  describe("ParallelParkingManager with no taz") {
    it("should return a response with an emergency stall") {

      val tazTreeMap = new TAZTreeMap(new QuadTree[TAZ](0, 0, 0, 0), scenarioCRS = geo.localCRS)
      tazTreeMap.searchQuadTree = Some(SearchQuadTree.getSearchQuadTree(tazTreeMap, Map.empty))

      val parkingManager = ParallelParkingManager.init(
        Map.empty[Id[ParkingZoneId], ParkingZone],
        beamConfig,
        tazTreeMap,
        geo.distUTMInMeters,
        boundingBox,
        seed = randomSeed,
        8
      )

      val inquiry = ParkingInquiry.init(centerSpaceTime, "work", triggerId = 173)
      val envelope = new Envelope(
        inquiry.destinationUtm.loc.getX + 1000,
        inquiry.destinationUtm.loc.getX - 1000,
        inquiry.destinationUtm.loc.getY + 1000,
        inquiry.destinationUtm.loc.getY - 1000
      )
      val response = parkingManager.processParkingInquiry(inquiry)
      assert(response.triggerId == 173)
      assert(response.stall.tazId.toString == "emergency")
      assert(envelope.contains(response.stall.locationUTM.getX, response.stall.locationUTM.getY))
    }
  }

  describe("ParallelParkingManager with one parking option") {
    it("should first return that only stall, and afterward respond with the default stall") {

      for {
        tazTreeMap <- ZonalParkingManagerSpec.mockTazTreeMap(
          List((coordCenterOfUTM, 10000)),
          startAtId = 1,
          167000,
          0,
          833000,
          10000000,
          scenarioCRS = geo.localCRS
        ) // one TAZ at agent coordinate
        oneParkingOption: Iterator[String] =
          """taz,parkingZoneId,parkingType,pricingModel,chargingPointType,numStalls,feeInCents,reservedFor
            |1,a,Workplace,FlatFee,None,1,1234,
            |
          """.stripMargin.split("\n").toIterator
        random = new Random(randomSeed)
        parking = ParkingZoneFileUtils.fromIterator(oneParkingOption, Some(beamConfig), None, random)
        parkingManager = ParallelParkingManager.init(
          parking.zones.toMap,
          beamConfig,
          tazTreeMap,
          geo.distUTMInMeters,
          boundingBox,
          randomSeed,
          8
        )
      } {

        // first request is handled with the only stall in the system
        val firstInquiry = ParkingInquiry.init(centerSpaceTime, "work", triggerId = 9902)
        val expectedFirstStall =
          ParkingStall(
            Id.create(1, classOf[TAZ]),
            ParkingZone.createId("a"),
            coordCenterOfUTM,
            12.34,
            None,
            Some(PricingModel.FlatFee(12.34)),
            ParkingType.Workplace,
            ParkingActivityType.Working,
            VehicleManager.AnyManager
          )
        val response1 = parkingManager.processParkingInquiry(firstInquiry)
        assert(
          response1 == ParkingInquiryResponse(expectedFirstStall, firstInquiry.requestId, firstInquiry.triggerId),
          "something is wildly broken"
        )

        // since only stall is in use, the second inquiry will be handled with the emergency stall
        val secondInquiry = ParkingInquiry.init(centerSpaceTime, "work", triggerId = 237)
        val response2 = parkingManager.processParkingInquiry(secondInquiry)
        val ParkingInquiryResponse(stall, responseId, triggerId) = response2
        if (
          stall.tazId == TAZ.EmergencyTAZId && responseId == secondInquiry.requestId && triggerId == secondInquiry.triggerId
        ) {
          // TODO there should be an assert here
        }
      }
    }
  }

  describe("ParallelParkingManager with one parking option") {
    it("should allow us to book and then release that stall") {

      for {
        tazTreeMap <- ZonalParkingManagerSpec.mockTazTreeMap(
          List((coordCenterOfUTM, 10000)),
          startAtId = 1,
          167000,
          0,
          833000,
          10000000,
          scenarioCRS = geo.localCRS
        ) // one TAZ at agent coordinate
        oneParkingOption: Iterator[String] =
          """taz,parkingZoneId,parkingType,pricingModel,chargingPointType,numStalls,feeInCents,reservedFor
          |1,a,Workplace,FlatFee,None,1,1234,
          |
          """.stripMargin.split("\n").toIterator
        random = new Random(randomSeed)
        parking = ParkingZoneFileUtils.fromIterator(oneParkingOption, Some(beamConfig), None, random)
        parkingManager = ParallelParkingManager.init(
          parking.zones.toMap,
          beamConfig,
          tazTreeMap,
          geo.distUTMInMeters,
          boundingBox,
          randomSeed,
          8
        )

      } {
        // note: ParkingInquiry constructor has a side effect of creating a new (unique) request id
        val firstInquiry = ParkingInquiry.init(centerSpaceTime, "work", triggerId = 3737)
        val secondInquiry = ParkingInquiry.init(centerSpaceTime, "work", triggerId = 190)
        val expectedTAZId = Id.create(1, classOf[TAZ])
        val expectedStall =
          ParkingStall(
            expectedTAZId,
            ParkingZone.createId("a"),
            coordCenterOfUTM,
            12.34,
            None,
            Some(PricingModel.FlatFee(12.34)),
            ParkingType.Workplace,
            ParkingActivityType.Working,
            VehicleManager.AnyManager
          )

        // request the stall
        val response1 = parkingManager.processParkingInquiry(firstInquiry)
        assert(
          response1 == ParkingInquiryResponse(expectedStall, firstInquiry.requestId, firstInquiry.triggerId),
          "something is wildly broken"
        )

        // release the stall
        val releaseParkingStall = ReleaseParkingStall(expectedStall, 0)
        parkingManager.processReleaseParkingStall(releaseParkingStall)

        // request the stall again
        val response2 = parkingManager.processParkingInquiry(secondInquiry)
        assert(
          response2 == ParkingInquiryResponse(expectedStall, secondInquiry.requestId, secondInquiry.triggerId),
          "something is wildly broken"
        )
      }
    }
  }

  describe("ParallelParkingManager with a known set of parking alternatives") {
    it("should allow us to book all of those options and then provide us emergency stalls after that point") {

      val random1 = new Random(1)

      // run this many trials of this test
      val trials = 5
      // the maximum number of parking stalls across all TAZs in each trial
      val maxParkingStalls = 10000
      // make inquiries (demand) over-saturate parking availability (supply)
      val maxInquiries = (maxParkingStalls.toDouble * 1.25).toInt

      // four square TAZs in a grid
      val tazList: List[(Coord, Double)] = List(
        (new Coord(25, 25), 2500),
        (new Coord(75, 25), 2500),
        (new Coord(25, 75), 2500),
        (new Coord(75, 75), 2500)
      )
      val middleOfWorld = new Coord(50, 50)

      for {
        _ <- 1 to trials
        numStalls = math.max(4, random1.nextInt(maxParkingStalls))
        tazTreeMap <- ZonalParkingManagerSpec.mockTazTreeMap(
          tazList,
          startAtId = 1,
          0,
          0,
          100,
          100,
          scenarioCRS = geo.localCRS
        )
        split = ZonalParkingManagerSpec.randomSplitOfMaxStalls(numStalls, 4, random1)
        parkingConfiguration: Iterator[String] = ZonalParkingManagerSpec.makeParkingConfiguration(split)
        random = new Random(randomSeed)
        parking = ParkingZoneFileUtils.fromIterator(parkingConfiguration, Some(beamConfig), None, random)
        parkingManager = ParallelParkingManager.init(
          parking.zones.toMap,
          beamConfig,
          tazTreeMap,
          geo.distUTMInMeters,
          boundingBox,
          randomSeed,
          1 // this test will work only in a single cluster because clusters are fully separated
        )
      } {

        val wasProvidedNonEmergencyParking: Iterable[Int] = for {
          _ <- 1 to maxInquiries
          req = ParkingInquiry.init(SpaceTime(middleOfWorld, 0), "work", triggerId = 902)
          response1 = parkingManager.processParkingInquiry(req)
          ParkingInquiryResponse(stall, _, _) = response1
          counted = if (stall.tazId != TAZ.EmergencyTAZId) 1 else 0
        } yield {
          counted
        }

        // if we counted how many inquiries were handled with non-emergency stalls, we can confirm this should match the numStalls
        // since we intentionally over-saturated parking demand
        val numWithNonEmergencyParking = wasProvidedNonEmergencyParking.sum
        numWithNonEmergencyParking should be(numStalls)
      }
    }
  }

  describe("ParallelParkingManager with loaded common data") {
    it("should return the correct stall") {
      val tazMap = taz.TAZTreeMap("test/input/beamville/taz-centers.csv", scenarioCRS = geo.localCRS)
      val stalls = InfrastructureUtils.loadStalls(
        "test/input/beamville/parking/taz-parking.csv",
        IndexedSeq.empty,
        tazMap.tazQuadTree,
        1.0,
        1.0,
        randomSeed,
        beamConfig,
        None
      )
      val parkingZones = InfrastructureUtils.loadParkingStalls(stalls)
      val zpm = ParallelParkingManager.init(
        parkingZones,
        beamConfig,
        tazMap,
        geo.distUTMInMeters,
        boundingBox,
        randomSeed,
        8
      )

      assertParkingResponse(
        zpm,
        new Coord(170308.0, 2964.0),
        "4",
        ParkingZone.createId("82"),
        FlatFee(0.0),
        ParkingType.Public,
        VehicleManager.AnyManager
      )

      assertParkingResponse(
        zpm,
        new Coord(166321.0, 1568.0),
        "1",
        ParkingZone.createId("80"),
        FlatFee(0.0),
        ParkingType.Public,
        VehicleManager.AnyManager
      )

      assertParkingResponse(
        zpm,
        new Coord(167141.3, 3326.017),
        "2",
        ParkingZone.createId("115"),
        FlatFee(0.0),
        ParkingType.Public,
        VehicleManager.AnyManager
      )
    }
  }

  describe("ParallelParkingManager with overlapping convex hulls sharing a TAZ") {
    it("should restore released stall capacity to the claiming worker instead of leaking") {
      val tazCoord = new Coord(500000, 5000000)
      val tazTreeMap = ZonalParkingManagerSpec
        .mockTazTreeMap(
          coords = List((tazCoord, 10000)),
          startAtId = 1,
          xMin = 167000,
          yMin = 0,
          xMax = 833000,
          yMax = 10000000,
          scenarioCRS = geo.localCRS
        )
        .get

      val oneParkingOption: Iterator[String] =
        """taz,parkingType,pricingModel,chargingPointType,numStalls,feeInCents,reservedFor,parkingZoneId
          |1,Workplace,FlatFee,None,1,500,,zone1
          |""".stripMargin.split("\n").toIterator
      val parking = ParkingZoneFileUtils.fromIterator(oneParkingOption, Some(beamConfig), None, new Random(randomSeed))
      val zones = parking.zones.toMap
      val zone = zones(ParkingZone.createId("zone1"))

      val gf = new GeometryFactory()
      val pgf = new PreparedGeometryFactory()
      val overlappingPolygon = gf.createPolygon(
        Array(
          new Coordinate(499000, 4999000),
          new Coordinate(501000, 4999000),
          new Coordinate(501000, 5001000),
          new Coordinate(499000, 5001000),
          new Coordinate(499000, 4999000)
        )
      )
      val hull = pgf.create(overlappingPolygon)
      val tazes = tazTreeMap.getTAZs.toVector
      // Two clusters with overlapping convex hulls both containing TAZ 1:
      // inquiries match workers(0) via convexHull.contains, while tazToWorker(1) maps to workers(1).
      val clusters = Vector(
        ParallelParkingManager.ParkingCluster(tazes, tazCoord, hull, "0", Map.empty[Id[Link], Link]),
        ParallelParkingManager.ParkingCluster(tazes, tazCoord, hull, "1", Map.empty[Id[Link], Link])
      )

      val ppm = new ParallelParkingManager(
        zones,
        tazTreeMap,
        clusters,
        geo.distUTMInMeters,
        boundingBox,
        beamConfig.beam.agentsim.agents.parking.search.params,
        beamConfig.beam.agentsim.agents.parking.fractionOfSameTypeZones,
        beamConfig.beam.agentsim.agents.parking.minNumberOfSameTypeZones,
        randomSeed,
        beamConfig.beam.agentsim.agents.parking.multinomialLogit,
        beamConfig.beam.agentsim.agents.parking.estimatedMinParkingDurationInSeconds
      )

      val inquiry1 = ParkingInquiry.init(SpaceTime(tazCoord, 0), "work", triggerId = 1)
      val response1 = ppm.processParkingInquiry(inquiry1)
      response1.stall.parkingZoneId shouldBe zone.parkingZoneId
      zone.stallsAvailable shouldBe 0

      ppm.processReleaseParkingStall(ReleaseParkingStall(response1.stall, 100)) shouldBe true
      zone.stallsAvailable shouldBe 1

      val inquiry2 = ParkingInquiry.init(SpaceTime(tazCoord, 100), "work", triggerId = 2)
      val response2 = ppm.processParkingInquiry(inquiry2)
      response2.stall.parkingZoneId shouldBe zone.parkingZoneId
      zone.stallsAvailable shouldBe 0
    }

    def makeSharedTazManager(numStalls: Int): (ParallelParkingManager, ParkingZone, Coord, Coord) = {
      val tazCoord = new Coord(500000, 5000000)
      val worker0Coord = tazCoord
      val worker1Coord = new Coord(500100, 5000000)
      val tazTreeMap = ZonalParkingManagerSpec
        .mockTazTreeMap(
          coords = List((tazCoord, 10000)),
          startAtId = 1,
          xMin = 167000,
          yMin = 0,
          xMax = 833000,
          yMax = 10000000,
          scenarioCRS = geo.localCRS
        )
        .get

      val parkingCsv: Iterator[String] =
        s"""taz,parkingType,pricingModel,chargingPointType,numStalls,feeInCents,reservedFor,parkingZoneId
           |1,Workplace,FlatFee,None,$numStalls,500,,zone1
           |""".stripMargin.split("\n").toIterator
      val parking = ParkingZoneFileUtils.fromIterator(parkingCsv, Some(beamConfig), None, new Random(randomSeed))
      val zones = parking.zones.toMap
      val zone = zones(ParkingZone.createId("zone1"))

      val gf = new GeometryFactory()
      val pgf = new PreparedGeometryFactory()
      def rectHull(xMin: Double, xMax: Double): org.locationtech.jts.geom.prep.PreparedGeometry = {
        val polygon = gf.createPolygon(
          Array(
            new Coordinate(xMin, 4999900),
            new Coordinate(xMax, 4999900),
            new Coordinate(xMax, 5000100),
            new Coordinate(xMin, 5000100),
            new Coordinate(xMin, 4999900)
          )
        )
        pgf.create(polygon)
      }
      // Overlapping hulls both sharing TAZ 1: worker0Coord is only in hull0, worker1Coord is only in hull1.
      val hull0 = rectHull(499900, 500050)
      val hull1 = rectHull(500020, 500200)
      val tazes = tazTreeMap.getTAZs.toVector
      val clusters = Vector(
        ParallelParkingManager.ParkingCluster(tazes, worker0Coord, hull0, "0", Map.empty[Id[Link], Link]),
        ParallelParkingManager.ParkingCluster(tazes, worker1Coord, hull1, "1", Map.empty[Id[Link], Link])
      )

      val ppm = new ParallelParkingManager(
        zones,
        tazTreeMap,
        clusters,
        geo.distUTMInMeters,
        boundingBox,
        beamConfig.beam.agentsim.agents.parking.search.params,
        beamConfig.beam.agentsim.agents.parking.fractionOfSameTypeZones,
        beamConfig.beam.agentsim.agents.parking.minNumberOfSameTypeZones,
        randomSeed,
        beamConfig.beam.agentsim.agents.parking.multinomialLogit,
        beamConfig.beam.agentsim.agents.parking.estimatedMinParkingDurationInSeconds
      )
      (ppm, zone, worker0Coord, worker1Coord)
    }

    it("should not re-serve an exhausted 1-stall shared zone to a sibling worker or record a phantom claim") {
      val (ppm, zone, worker0Coord, worker1Coord) = makeSharedTazManager(numStalls = 1)

      val response1 = ppm.processParkingInquiry(ParkingInquiry.init(SpaceTime(worker0Coord, 0), "work", triggerId = 1))
      response1.stall.parkingZoneId shouldBe zone.parkingZoneId
      zone.stallsAvailable shouldBe 0

      // Routed to workers(1): must see the zone as exhausted and fall back to emergency
      val response2 = ppm.processParkingInquiry(ParkingInquiry.init(SpaceTime(worker1Coord, 10), "work", triggerId = 2))
      response2.stall.tazId shouldBe TAZ.EmergencyTAZId
      response2.stall.parkingZoneId shouldBe ParkingZone.EmergencyParkingZone.parkingZoneId
      zone.stallsAvailable shouldBe 0

      // Releasing the emergency stall must not alter zone1 capacity
      ppm.processReleaseParkingStall(ReleaseParkingStall(response2.stall, 20)) shouldBe true
      zone.stallsAvailable shouldBe 0

      // Release from workers(0) must sync workers(1) so workers(1) can now claim zone1
      ppm.processReleaseParkingStall(ReleaseParkingStall(response1.stall, 30)) shouldBe true
      zone.stallsAvailable shouldBe 1

      val response3 = ppm.processParkingInquiry(ParkingInquiry.init(SpaceTime(worker1Coord, 40), "work", triggerId = 3))
      response3.stall.parkingZoneId shouldBe zone.parkingZoneId
      zone.stallsAvailable shouldBe 0
    }

    it("should support claiming and releasing a shared 2-stall zone across both workers without leaking capacity") {
      val (ppm, zone, worker0Coord, worker1Coord) = makeSharedTazManager(numStalls = 2)

      val r1 = ppm.processParkingInquiry(ParkingInquiry.init(SpaceTime(worker0Coord, 0), "work", triggerId = 1))
      r1.stall.parkingZoneId shouldBe zone.parkingZoneId
      zone.stallsAvailable shouldBe 1

      val r2 = ppm.processParkingInquiry(ParkingInquiry.init(SpaceTime(worker1Coord, 10), "work", triggerId = 2))
      r2.stall.parkingZoneId shouldBe zone.parkingZoneId
      zone.stallsAvailable shouldBe 0

      val r3 = ppm.processParkingInquiry(ParkingInquiry.init(SpaceTime(worker0Coord, 20), "work", triggerId = 3))
      r3.stall.tazId shouldBe TAZ.EmergencyTAZId
      val r4 = ppm.processParkingInquiry(ParkingInquiry.init(SpaceTime(worker1Coord, 30), "work", triggerId = 4))
      r4.stall.tazId shouldBe TAZ.EmergencyTAZId
      zone.stallsAvailable shouldBe 0

      ppm.processReleaseParkingStall(ReleaseParkingStall(r1.stall, 40)) shouldBe true
      zone.stallsAvailable shouldBe 1
      ppm.processReleaseParkingStall(ReleaseParkingStall(r2.stall, 50)) shouldBe true
      zone.stallsAvailable shouldBe 2

      // Re-claim in reverse worker order and release again
      val r5 = ppm.processParkingInquiry(ParkingInquiry.init(SpaceTime(worker1Coord, 60), "work", triggerId = 5))
      r5.stall.parkingZoneId shouldBe zone.parkingZoneId
      val r6 = ppm.processParkingInquiry(ParkingInquiry.init(SpaceTime(worker0Coord, 70), "work", triggerId = 6))
      r6.stall.parkingZoneId shouldBe zone.parkingZoneId
      zone.stallsAvailable shouldBe 0

      ppm.processReleaseParkingStall(ReleaseParkingStall(r5.stall, 80)) shouldBe true
      ppm.processReleaseParkingStall(ReleaseParkingStall(r6.stall, 90)) shouldBe true
      zone.stallsAvailable shouldBe 2
    }
  }

  private def assertParkingResponse(
    spm: ParkingNetwork,
    coord: Coord,
    tazId: String,
    parkingZoneId: Id[ParkingZoneId],
    pricingModel: PricingModel,
    parkingType: ParkingType,
    reservedFor: ReservedFor
  ) = {
    val inquiry = ParkingInquiry.init(SpaceTime(coord, 0), "init", reservedFor, triggerId = 77370)
    val response = spm.processParkingInquiry(inquiry)
    val tazId1 = Id.create(tazId, classOf[TAZ])
    val expectedStall =
      ParkingStall(
        tazId1,
        parkingZoneId,
        coord,
        0.0,
        None,
        Some(pricingModel),
        parkingType,
        ParkingActivityType.Miscellaneous,
        reservedFor = reservedFor
      )
    assert(
      response == ParkingInquiryResponse(expectedStall, inquiry.requestId, inquiry.triggerId),
      "something is wildly broken"
    )
  }

  override def afterAll(): Unit = {
    shutdown()
  }
}
