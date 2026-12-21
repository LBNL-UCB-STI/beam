package beam.agentsim.infrastructure.parking

import beam.agentsim.agents.vehicles.VehicleCategory.{Class12aVocational, Class456Vocational, MediumDutyPassenger}
import beam.agentsim.agents.vehicles.{VehicleCategory, VehicleManager}
import beam.agentsim.infrastructure.charging.ChargingPointType
import beam.agentsim.infrastructure.parking.ParkingZoneFileUtils.VehicleRestrictionKey
import beam.agentsim.infrastructure.parking.ParkingZoneFileUtils.VehicleRestrictionKey.CategoryOnly
import beam.agentsim.infrastructure.parking.ParkingZoneFileUtilsSpec.PositiveTestData
import beam.agentsim.infrastructure.taz.TAZ
import beam.sim.config.BeamConfig
import beam.utils.TestConfigUtils.testConfig
import com.typesafe.config.ConfigValueFactory
import org.matsim.api.core.v01.Id
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import scala.util.Random

class ParkingZoneFileUtilsSpec extends AnyWordSpec with Matchers {
  "ParkingZoneFileUtils" when {
    ".fromIterator" when {
      "positive tests" when {
        "a row contains all valid entries" should {
          "construct a ParkingZone collection and random lookup tree" in new ParkingZoneFileUtilsSpec.PositiveTestData {
            val ParkingZoneFileUtils.ParkingLoadingAccumulator(
              collection,
              lookupTree,
              totalRows,
              failedRows,
              zeroStallRows
            ) =
              ParkingZoneFileUtils.fromIterator(validRow, None, None)
            totalRows should equal(1)
            failedRows should equal(0)
            zeroStallRows should equal(0)
            lookupTree.get(Id.create("1", classOf[TAZ])) match {
              case None => fail("should contain TAZ with id = 1 in the lookup tree")
              case Some(lookupSubtree) =>
                lookupSubtree.get(ParkingType.Residential) match {
                  case None                     => fail("should contain a 'residential' parking type under TAZ 1 in the lookup tree")
                  case Some(listOfParkingZones) =>
                    // confirm lookup table and collection have correct attributes
                    lookupSubtree.size should equal(1)
                    lookupTree.size should equal(1)
                    listOfParkingZones.length should equal(1)

                    // extract parking zone based on discovered zone id
                    val foundParkingZoneId: Id[ParkingZoneId] = listOfParkingZones.head
                    val parkingZone: ParkingZone = collection(foundParkingZoneId)

                    // confirm parking zone has correct attributes
                    parkingZone.parkingZoneId should equal(foundParkingZoneId)
                    parkingZone.maxStalls should equal(testNumStalls)
                    parkingZone.stallsAvailable should equal(testNumStalls)
                    parkingZone.pricingModel match {
                      case None                             => fail("should have found a pricing model in the parking zone")
                      case Some(PricingModel.FlatFee(cost)) => cost should equal(testFeeInDollars)
                      case x                                => fail(s"found $x but expected $testPricingModel pricing model type in the parking zone")
                    }
                    parkingZone.chargingPointType match {
                      case None => fail("should have found a charging point in the parking zone")
                      case Some(chargingPoint) =>
                        chargingPoint should equal(ChargingPointType.TeslaSuperCharger)
                    }
                    parkingZone.reservedFor should be(VehicleManager.AnyManager)
                    parkingZone.timeRestrictions should be(
                      Map(
                        CategoryOnly(VehicleCategory.Class12aVocational) -> Range(3600, 43200),
                        CategoryOnly(VehicleCategory.Class456Vocational) -> Range(48600, 61200)
                      )
                    )
                }
            }
          }
        }
        "a row contains all valid entries, using some empty columns where optional" ignore {
          "construct a ParkingZone collection and random lookup tree" in new ParkingZoneFileUtilsSpec.PositiveTestData {}
        }
        "time restriction" should {
          "be parsed" in new PositiveTestData {
            val result: ParkingZoneFileUtils.ParkingLoadingAccumulator =
              ParkingZoneFileUtils.fromIterator(timeRestrictionData, None, None)
            result.failedRows should be(0)
            result.totalRows should be(2)
            result.zones(Id.create("parkingZone1", classOf[ParkingZoneId])).timeRestrictions should be(
              Map(
                CategoryOnly(MediumDutyPassenger) -> (18600 until 27000),
                CategoryOnly(Class456Vocational)  -> (63000 until 86400),
                CategoryOnly(Class12aVocational)  -> (0 until 63000)
              )
            )
            result.zones(Id.create("parkingZone2", classOf[ParkingZoneId])).timeRestrictions should be(
              Map(
                CategoryOnly(Class456Vocational) -> (63000 until 86400),
                CategoryOnly(Class12aVocational) -> (0 until 63000)
              )
            )
            println(result.zones)
          }
        }
        "parkingCostScalingFactor is 1.0 in config even when agentSampleSizeAsFractionOfPopulation < 1.0" should {
          "keep parking fees unscaled in test sfbay-base.conf and beam-template.conf" in new PositiveTestData {
            val sfbayConf = testConfig("test/input/sf-bay/sfbay-base.conf")
              .withValue("beam.agentsim.agentSampleSizeAsFractionOfPopulation", ConfigValueFactory.fromAnyRef(0.1))
              .resolve()
            val sfbayBeamConfig = BeamConfig(sfbayConf)
            sfbayBeamConfig.beam.agentsim.taz.parkingCostScalingFactor shouldBe 1.0

            val beamvilleConf = testConfig("test/input/beamville/beam.conf")
              .withValue("beam.agentsim.agentSampleSizeAsFractionOfPopulation", ConfigValueFactory.fromAnyRef(0.1))
              .resolve()
            val beamvilleBeamConfig = BeamConfig(beamvilleConf)
            beamvilleBeamConfig.beam.agentsim.taz.parkingCostScalingFactor shouldBe 1.0

            val pricedRow: Iterator[String] =
              """taz,parkingType,pricingModel,chargingPointType,numStalls,feeInCents,reservedFor
                |1,Public,FlatFee,NoCharger,100,1000,
                |""".stripMargin.split("\n").toIterator
            val result = ParkingZoneFileUtils.fromIterator(
              pricedRow,
              Some(sfbayBeamConfig),
              None,
              parkingStallCountScalingFactor = sfbayBeamConfig.beam.agentsim.taz.parkingStallCountScalingFactor,
              parkingCostScalingFactor = sfbayBeamConfig.beam.agentsim.taz.parkingCostScalingFactor
            )
            result.failedRows shouldBe 0
            result.zones.size shouldBe 1
            val zone = result.zones.values.head
            zone.maxStalls shouldBe 10
            zone.pricingModel shouldBe Some(PricingModel.FlatFee(10.0))
          }
        }
      }
      "negative tests" when {
        "parking type doesn't exist" should {
          "have one failed row" in new ParkingZoneFileUtilsSpec.NegativeTestData {
            val result: ParkingZoneFileUtils.ParkingLoadingAccumulator =
              ParkingZoneFileUtils.fromIterator(badParkingType, None, None)
            result.failedRows should equal(1)
          }
//          "throw an error" in new ParkingZoneFileUtilsSpec.NegativeTestData {
//            an [java.io.IOException] should be thrownBy ParkingZoneFileUtils.fromIterator(badParkingType)
//          }
        }
        "pricing model doesn't exist" should {
          "have one failed row" in new ParkingZoneFileUtilsSpec.NegativeTestData {
            val result: ParkingZoneFileUtils.ParkingLoadingAccumulator =
              ParkingZoneFileUtils.fromIterator(badPricingModel, None, None)
            result.failedRows should equal(1)
          }
//          "throw an error" in new ParkingZoneFileUtilsSpec.NegativeTestData {
//            an [java.io.IOException] should be thrownBy ParkingZoneFileUtils.fromIterator(badPricingModel)
//          }
        }
        "charging type doesn't exist" ignore {
          "have one failed row" in new ParkingZoneFileUtilsSpec.NegativeTestData {
            val result: ParkingZoneFileUtils.ParkingLoadingAccumulator =
              ParkingZoneFileUtils.fromIterator(badChargingType, None, None)
            result.failedRows should equal(1)
          }
//          "throw an error" in new ParkingZoneFileUtilsSpec.NegativeTestData {
//            an [java.io.IOException] should be thrownBy ParkingZoneFileUtils.fromIterator(badChargingType)
//          }
        }
        "non-numeric number of stalls" should {
          "have one failed row" in new ParkingZoneFileUtilsSpec.NegativeTestData {
            val result: ParkingZoneFileUtils.ParkingLoadingAccumulator =
              ParkingZoneFileUtils.fromIterator(badNumStalls, None, None)
            result.failedRows should equal(1)
          }
//          "throw an error" in new ParkingZoneFileUtilsSpec.NegativeTestData {
//            an [java.io.IOException] should be thrownBy ParkingZoneFileUtils.fromIterator(badNumStalls)
//          }
        }
        "invalid (negative) number of stalls" should {
          "have one failed row" in new ParkingZoneFileUtilsSpec.NegativeTestData {
            val result: ParkingZoneFileUtils.ParkingLoadingAccumulator =
              ParkingZoneFileUtils.fromIterator(invalidNumStalls, None, None)
            result.failedRows should equal(1)
          }
//          "throw an error" in new ParkingZoneFileUtilsSpec.NegativeTestData {
//            an [java.io.IOException] should be thrownBy ParkingZoneFileUtils.fromIterator(invalidNumStalls)
//          }
        }
        "non-numeric fee in cents" should {
          "have one failed row" in new ParkingZoneFileUtilsSpec.NegativeTestData {
            val result: ParkingZoneFileUtils.ParkingLoadingAccumulator =
              ParkingZoneFileUtils.fromIterator(badFeeInCents, None, None)
            result.failedRows should equal(1)
          }
//          "throw an error" in new ParkingZoneFileUtilsSpec.NegativeTestData {
//            an [java.io.IOException] should be thrownBy ParkingZoneFileUtils.fromIterator(badFeeInCents)
//          }
        }
      }
    }

    "Time restriction parser" when {
      "parses time restriction" should {
        "extract correct values" in {
          val restrictions =
            VehicleRestrictionKey.parseTimeRestrictions("Class12aVocational|1-12;Class456Vocational|13:30-17")
          restrictions should be(
            Map(
              VehicleRestrictionKey.CategoryOnly(VehicleCategory.Class12aVocational) -> Range(3600, 43200),
              VehicleRestrictionKey.CategoryOnly(VehicleCategory.Class456Vocational) -> Range(48600, 61200)
            )
          )
        }
      }
    }

  }
}

object ParkingZoneFileUtilsSpec {

  trait PositiveTestData {
    val testChargingType: ChargingPointType = ChargingPointType.TeslaSuperCharger
    val testNumStalls: Int = 7
    val testFeeInCents: Int = 100
    val testFeeInDollars: Int = testFeeInCents / 100
    val testPricingModel: String = "FlatFee"

    val validRow: Iterator[String] =
      s"""taz,parkingType,pricingModel,chargingPointType,numStalls,feeInCents,reservedFor,timeRestrictions
         |1,Residential,$testPricingModel,$testChargingType,$testNumStalls,$testFeeInCents,class12aVocational|Class456Vocational,Class12aVocational|1-12;Class456Vocational|13:30-17
      """.stripMargin.split("\n").toIterator

    val validRowWithEmpties: Iterator[String] =
      s"""taz,parkingType,pricingModel,chargingPointType,numStalls,feeInCents,reservedFor
         |1,Residential,,,$testNumStalls,$testFeeInCents,
      """.stripMargin.split("\n").toIterator

    val parkingWithLocation: Iterator[String] =
      """taz,parkingType,pricingModel,chargingPointType,numStalls,feeInCents,reservedFor,timeRestrictions,parkingZoneId,locationX,locationY
        |100026,Public,FlatFee,level2(7.2|AC),1000,0.0,default(Any),,8,552641.0259207832,4182791.3318920964
        |100026,Public,Block,level2(7.2|AC),10,0.0,default(Any),,2,552628.1558583267,4182794.311948398
        |100026,Residential,Block,dcfast(50.0|DC),100,0.0,default(Any),,4,552683.6140483634,4182803.3378544813
        |100026,Residential,FlatFee,NoCharger,100,0.0,default(Any),,5,552683.6140483634,4182803.3378544813
        |100026,Residential,FlatFee,level1(2.3|AC),10,0.0,default(Any),,1,552628.1558583267,4182794.311948398
        |100026,Residential,Block,dcfast(50.0|DC),1000,0.0,default(Any),,7,552641.0259207832,4182791.3318920964
        |100026,Workplace,FlatFee,ultrafast(250.0|DC),100,0.0,default(Any),,6,552683.6140483634,4182803.3378544813
        |100026,Workplace,FlatFee,dcfast(50.0|DC),10,0.0,default(Any),,3,552628.1558583267,4182794.311948398
        |100100,Workplace,FlatFee,ultrafast(250.0|DC),10000,0.0,default(Any),,11,549303.5066888432,4180190.870930109
        |100100,Workplace,FlatFee,level2(7.2|AC),10000,0.0,default(Any),,9,549199.9541597087,4180090.2839715164
        |100100,Workplace,FlatFee,ultrafast(250.0|DC),10000,0.0,default(Any),,10,549199.9541597087,4180090.2839715164
      """.stripMargin.split("\n").toIterator

    val timeRestrictionData: Iterator[String] =
      """taz,parkingType,pricingModel,chargingPointType,numStalls,feeInCents,reservedFor,timeRestrictions,parkingZoneId
        |4,Public,FlatFee,NoCharger,10,0,,MediumDutyPassenger|5:10-7:30;Class456Vocational|17:30-24;Class12aVocational|0-17:30,parkingZone1
        |4,Public,Block,NoCharger,20,0,,Class456Vocational|17:30-24;Class12aVocational|0-17:30,parkingZone2""".stripMargin
        .split("\n")
        .toIterator
  }

  trait NegativeTestData {

    val badParkingType: Iterator[String] =
      """taz,parkingType,pricingModel,chargingPointType,numStalls,feeInCents,reservedFor
        |1,Foo,FlatFee,TeslaSuperCharger,7,0,
        |2,Public,Block,TeslaSuperCharger,18,0,
        |
      """.stripMargin.split("\n").toIterator

    val badPricingModel: Iterator[String] =
      """taz,parkingType,pricingModel,chargingPointType,numStalls,feeInCents,reservedFor
        |1,Workplace,Foo,TeslaSuperCharger,7,0,
        |2,Public,Block,TeslaSuperCharger,18,0,
        |
      """.stripMargin.split("\n").toIterator

    val badChargingType: Iterator[String] =
      """taz,parkingType,pricingModel,chargingPointType,numStalls,feeInCents,reservedFor
        |1,Workplace,FlatFee,Foo,7,0,
        |2,Public,Block,TeslaSuperCharger,18,0,
        |
      """.stripMargin.split("\n").toIterator

    val badNumStalls: Iterator[String] =
      """taz,parkingType,pricingModel,chargingPointType,numStalls,feeInCents,reservedFor
        |1,Workplace,FlatFee,TeslaSuperCharger,Foo,0,
        |2,Public,Block,TeslaSuperCharger,18,0,
        |
      """.stripMargin.split("\n").toIterator

    val invalidNumStalls: Iterator[String] =
      """taz,parkingType,pricingModel,chargingPointType,numStalls,feeInCents,reservedFor
        |1,Workplace,FlatFee,TeslaSuperCharger,-1,0,
        |2,Public,Block,TeslaSuperCharger,18,0,
        |
      """.stripMargin.split("\n").toIterator

    val badFeeInCents: Iterator[String] =
      """taz,parkingType,pricingModel,chargingPointType,numStalls,feeInCents,reservedFor
        |1,Workplace,FlatFee,TeslaSuperCharger,7,Foo,
        |2,Public,Block,TeslaSuperCharger,18,0,
        |
      """.stripMargin.split("\n").toIterator
  }
}
