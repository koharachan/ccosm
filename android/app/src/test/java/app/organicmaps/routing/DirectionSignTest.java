package app.organicmaps.routing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import app.organicmaps.sdk.routing.CarDirection;
import app.organicmaps.sdk.routing.RoadInfo;
import java.util.List;
import org.junit.Test;

public class DirectionSignTest
{
  private static final int MOTORWAY = 1;
  private static final int TRUNK = 2;
  private static final int PRIMARY = 3;
  private static final int LIVING_STREET = 6;

  private static RoadInfo road(String name, String ref, int highwayClass)
  {
    return new RoadInfo(name, null, name, ref, "", "", "", false, highwayClass);
  }

  private static RoadInfo exit(String number, String destinationRef, String destination)
  {
    return new RoadInfo("", null, "", "", number, destinationRef, destination, true, 0);
  }

  private static DirectionSign sign(RoadInfo current, RoadInfo next, double distanceM)
  {
    return DirectionSign.from(current, next, CarDirection.TURN_RIGHT, distanceM, -1);
  }

  @Test
  public void expresswayExit()
  {
    final RoadInfo current = road("深岑高速", "G2518", MOTORWAY);
    final RoadInfo next = exit("53", "G4;S3;G107;S359", "宝安; 福田; 东莞; 广州; 深圳");
    assertNull(sign(current, next, 2100));

    final DirectionSign sign = sign(current, next, 1900);
    assertEquals(DirectionSign.Style.EXPRESSWAY, sign.style());
    assertEquals("53", sign.exit());
    assertEquals(List.of("宝安", "福田", "东莞", "广州"), sign.destinations());
    assertEquals(List.of(DirectionSign.ShieldType.NATIONAL_EXPRESSWAY, DirectionSign.ShieldType.PROVINCIAL_EXPRESSWAY,
                         DirectionSign.ShieldType.NATIONAL_ROAD),
                 sign.shields().stream().map(DirectionSign.Shield::type).toList());
    assertFalse(sign.showBand());
  }

  @Test
  public void growsNearTurn()
  {
    final RoadInfo current = road("", "", MOTORWAY);
    float previous = -1;
    for (double distance : new double[] {2000, 1500, 1000, 500, 300})
    {
      final DirectionSign sign = sign(current, exit("1", "", ""), distance);
      assertTrue(sign.progress() > previous);
      assertEquals(distance <= 1000, sign.showBand());
      assertEquals(distance <= 300, sign.isNear());
      previous = sign.progress();
    }
    assertEquals(1, previous, 0);
  }

  @Test
  public void showDistanceDependsOnRoad()
  {
    final RoadInfo next = road("金田路", "", 0);
    assertNotNull(sign(road("", "", TRUNK), next, 1000));
    assertNull(sign(road("", "", PRIMARY), next, 510));
    assertNotNull(sign(road("", "", PRIMARY), next, 490));
    assertNull(sign(road("", "", LIVING_STREET), next, 310));
    assertNotNull(sign(road("", "", LIVING_STREET), next, 290));
    assertNotNull(DirectionSign.from(road("", "", 0), next, CarDirection.TURN_LEFT, 900, 80 / 3.6));
  }

  @Test
  public void cityRoad()
  {
    final DirectionSign sign = sign(road("深南大道", "", 0), road("金田路", "", 0), 100);
    assertEquals(DirectionSign.Style.ROAD, sign.style());
    assertEquals("金田路", sign.road());
    assertTrue(sign.shields().isEmpty());

    // Signs of entrances are green.
    final DirectionSign entrance = sign(road("政通路", "", 0), road("环城高速", "S15; S81; AH1", 0), 100);
    assertEquals(DirectionSign.Style.EXPRESSWAY, entrance.style());
    assertEquals(2, entrance.shields().size());

    final DirectionSign provincial = sign(road("", "", 0), road("松白路", "S359", PRIMARY), 100);
    assertEquals(DirectionSign.Style.ROAD, provincial.style());
    assertEquals(DirectionSign.ShieldType.PROVINCIAL_ROAD, provincial.shields().get(0).type());
  }

  @Test
  public void nothingToWrite()
  {
    final RoadInfo current = road("深南大道", "", 0);
    assertNull(sign(current, road("", "", 0), 100));
    assertNull(DirectionSign.from(current, current, CarDirection.REACHED_YOUR_DESTINATION, 100, -1));
    assertNull(DirectionSign.from(current, current, CarDirection.ENTER_ROUND_ABOUT, 100, -1));
  }
}
