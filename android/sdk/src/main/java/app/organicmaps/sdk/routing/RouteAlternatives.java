package app.organicmaps.sdk.routing;

import androidx.annotation.NonNull;

/** Routes to choose from before the navigation starts. */
public final class RouteAlternatives
{
  private RouteAlternatives() {}

  /** All built routes, including the selected one. */
  @NonNull
  public static RouteSummary[] getRoutes()
  {
    return nativeGetRoutes();
  }

  public static int getSelectedIndex()
  {
    return nativeGetSelectedIndex();
  }

  /** The regular "route is built" event is sent if the route was changed. */
  public static boolean select(int index)
  {
    return nativeSelect(index);
  }

  /** Shows the text near the finish point on the map. */
  public static void setArrivalText(@NonNull String text)
  {
    nativeSetArrivalText(text);
  }

  @NonNull
  private static native RouteSummary[] nativeGetRoutes();
  private static native int nativeGetSelectedIndex();
  private static native boolean nativeSelect(int index);
  private static native void nativeSetArrivalText(@NonNull String text);
}
