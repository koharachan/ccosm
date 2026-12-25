package app.organicmaps.sdk.routing;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;

/** Description of one of the built routes. */
public final class RouteSummary
{
  // Values and order must be in sync with routing::RouteLabel in C++.
  public enum Label
  {
    Recommended,
    Fastest,
    Shortest,
    NoTolls,
    NoMotorways,
    Alternative,
    BigRoads,
    SmallRoads
  }

  public final int timeSec;
  public final double distanceM;
  /** Negative if there is no elevation data. */
  public final int ascentM;
  public final int trafficLights;
  @NonNull
  public final Label label;

  // Called from JNI.
  @Keep
  public RouteSummary(int timeSec, double distanceM, int ascentM, int trafficLights, int label)
  {
    this.timeSec = timeSec;
    this.distanceM = distanceM;
    this.ascentM = ascentM;
    this.trafficLights = trafficLights;
    this.label = Label.values()[label];
  }
}
