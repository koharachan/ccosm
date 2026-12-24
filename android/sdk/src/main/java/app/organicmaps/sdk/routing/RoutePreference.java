package app.organicmaps.sdk.routing;

import androidx.annotation.NonNull;
import app.organicmaps.sdk.Router;
import java.util.ArrayList;
import java.util.List;

/** What the route should be optimized for. Values and order must be in sync with routing::RoutePreference in C++. */
public enum RoutePreference
{
  Recommended,
  PreferMotorways,
  AvoidMotorways,
  AvoidTolls,
  BigRoads,
  Fastest,
  Shortest,
  AvoidSteps,
  SmallRoads;

  /** Returns an empty list if the routing engine has no preferences for the router. */
  @NonNull
  public static List<RoutePreference> getSupported(@NonNull Router router)
  {
    final List<RoutePreference> result = new ArrayList<>();
    for (int value : nativeGetSupported(router.ordinal()))
      result.add(values()[value]);
    return result;
  }

  @NonNull
  public static RoutePreference get(@NonNull Router router)
  {
    return values()[nativeGet(router.ordinal())];
  }

  public static void set(@NonNull Router router, @NonNull RoutePreference preference)
  {
    nativeSet(router.ordinal(), preference.ordinal());
  }

  @NonNull
  private static native int[] nativeGetSupported(int router);
  private static native int nativeGet(int router);
  private static native void nativeSet(int router, int preference);
}
