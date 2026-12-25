package app.organicmaps.routing;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.routing.CarDirection;
import app.organicmaps.sdk.routing.RoadInfo;
import app.organicmaps.sdk.routing.RoutingInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/// What is written on the direction sign before the next turn. Colors follow GB 5768.
public record DirectionSign(@NonNull Style style, @NonNull String exit, @NonNull List<Shield> shields,
                            @NonNull List<String> destinations, @NonNull String road, @NonNull CarDirection direction,
                            float progress, boolean isNear, boolean showBand)
{
  public enum Style
  {
    EXPRESSWAY,
    ROAD,
  }

  public enum ShieldType
  {
    NATIONAL_EXPRESSWAY,
    PROVINCIAL_EXPRESSWAY,
    NATIONAL_ROAD,
    PROVINCIAL_ROAD,
    OTHER,
  }

  public record Shield(@NonNull ShieldType type, @NonNull String text) {}

  // Values of ftypes::HighwayClass.
  private static final int CLASS_MOTORWAY = 1;
  private static final int CLASS_TRUNK = 2;
  private static final int CLASS_SECONDARY = 4;

  private static final double FAST_ROAD_SPEED_LIMIT_MPS = 70 / 3.6;

  private static final int MAX_SHIELDS = 3;
  private static final int MAX_DESTINATIONS = 4;

  private static final Pattern NATIONAL_EXPRESSWAY = Pattern.compile("G(\\d{1,2}|\\d{4})[A-Z]?");
  private static final Pattern PROVINCIAL_EXPRESSWAY = Pattern.compile("S(\\d{1,2}|\\d{4})[A-Z]?");
  private static final Pattern NATIONAL_ROAD = Pattern.compile("G\\d{3}");
  private static final Pattern PROVINCIAL_ROAD = Pattern.compile("S\\d{3}");
  /// Numbers of the Asian highway network aren't written on Chinese signs.
  private static final Pattern IGNORED = Pattern.compile("AH\\d+");

  /// @return null if the turn is too far or there is nothing to write except the arrow and the distance.
  @Nullable
  public static DirectionSign from(@NonNull RoutingInfo info)
  {
    return from(info.currentRoadInfo, info.nextRoadInfo, info.carDirection, info.distToTurnMeters, info.speedLimitMps);
  }

  @Nullable
  static DirectionSign from(@NonNull RoadInfo current, @NonNull RoadInfo next, @NonNull CarDirection direction,
                            double distanceM, double speedLimitMps)
  {
    if (direction == CarDirection.NO_TURN || direction == CarDirection.START_AT_THE_END_OF_STREET
        || direction == CarDirection.REACHED_YOUR_DESTINATION || CarDirection.isRoundAbout(direction))
      return null;

    final boolean onExpressway = isExpressway(current);
    final double showDistanceM = getShowDistance(current, onExpressway, speedLimitMps);
    if (distanceM > showDistanceM)
      return null;

    // Shields of the exit tell where it leads, so they are more important than the number of the ramp itself.
    List<Shield> shields = parseShields(next.destinationRef);
    if (shields.isEmpty())
      shields = parseShields(next.ref);
    final List<String> destinations = split(next.destination, MAX_DESTINATIONS);
    final String road = destinations.contains(next.name) ? "" : next.name;
    if (shields.isEmpty() && destinations.isEmpty() && road.isEmpty() && next.junctionRef.isEmpty())
      return null;

    final boolean isGreen = isExpressway(next) || (onExpressway && !current.isLink);
    final double nearM = onExpressway ? 300 : 100;
    final double progress = 1 - (distanceM - nearM) / (showDistanceM - nearM);
    return new DirectionSign(isGreen ? Style.EXPRESSWAY : Style.ROAD, next.junctionRef.replace(";", " "), shields,
                             destinations, road, direction, (float) Math.max(0, Math.min(1, progress)),
                             distanceM <= nearM, distanceM <= showDistanceM / 2);
  }

  private static double getShowDistance(@NonNull RoadInfo road, boolean isExpressway, double speedLimitMps)
  {
    if (isExpressway)
      return 2000;
    if (road.highwayClass == CLASS_TRUNK || speedLimitMps >= FAST_ROAD_SPEED_LIMIT_MPS)
      return 1000;
    // The class is unknown (0) for most of the online roads.
    return road.highwayClass <= CLASS_SECONDARY ? 500 : 300;
  }

  private static boolean isExpressway(@NonNull RoadInfo road)
  {
    if (road.highwayClass == CLASS_MOTORWAY)
      return true;
    for (Shield shield : parseShields(road.destinationRef.isEmpty() ? road.ref : road.destinationRef))
      if (shield.type == ShieldType.NATIONAL_EXPRESSWAY || shield.type == ShieldType.PROVINCIAL_EXPRESSWAY)
        return true;
    return false;
  }

  @NonNull
  private static List<Shield> parseShields(@NonNull String refs)
  {
    final List<Shield> shields = new ArrayList<>();
    for (String ref : split(refs, Integer.MAX_VALUE))
      if (shields.size() < MAX_SHIELDS && !IGNORED.matcher(ref).matches())
        shields.add(new Shield(getShieldType(ref), ref));
    return shields;
  }

  @NonNull
  private static ShieldType getShieldType(@NonNull String ref)
  {
    if (NATIONAL_EXPRESSWAY.matcher(ref).matches())
      return ShieldType.NATIONAL_EXPRESSWAY;
    if (PROVINCIAL_EXPRESSWAY.matcher(ref).matches())
      return ShieldType.PROVINCIAL_EXPRESSWAY;
    if (NATIONAL_ROAD.matcher(ref).matches())
      return ShieldType.NATIONAL_ROAD;
    if (PROVINCIAL_ROAD.matcher(ref).matches())
      return ShieldType.PROVINCIAL_ROAD;
    return ShieldType.OTHER;
  }

  @NonNull
  private static List<String> split(@NonNull String list, int max)
  {
    final List<String> items = new ArrayList<>();
    for (String item : list.split(";"))
    {
      final String trimmed = item.trim();
      if (!trimmed.isEmpty() && !items.contains(trimmed) && items.size() < max)
        items.add(trimmed);
    }
    return items;
  }
}
