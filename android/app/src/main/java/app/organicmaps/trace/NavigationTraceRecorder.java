package app.organicmaps.trace;

import android.content.Context;
import android.location.Location;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.R;
import app.organicmaps.sdk.Router;
import app.organicmaps.sdk.bookmarks.data.MapObject;
import app.organicmaps.sdk.routing.RoutingController;
import app.organicmaps.sdk.util.StringUtils;
import app.organicmaps.sdk.util.concurrency.ThreadPool;
import app.organicmaps.sdk.util.log.Logger;
import java.io.IOException;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Records one navigation, from its start until the arrival or cancellation. */
public final class NavigationTraceRecorder
{
  private static final String TAG = NavigationTraceRecorder.class.getSimpleName();
  private static final int MIN_POINTS = 2;

  @NonNull
  private final Context mContext;
  @NonNull
  private final Router mRouter;
  @NonNull
  private final String mFrom;
  @NonNull
  private final String mTo;
  @NonNull
  private final NavigationTrace mTrace = new NavigationTrace();

  private NavigationTraceRecorder(@NonNull Context context)
  {
    mContext = context;
    // The route points are removed before the navigation service is stopped.
    final RoutingController controller = RoutingController.get();
    mRouter = controller.getLastRouterType();
    mFrom = getName(controller.getStartPoint());
    mTo = getName(controller.getEndPoint());
  }

  /** @return null if the user has not turned the upload on. */
  @Nullable
  public static NavigationTraceRecorder start(@NonNull Context context)
  {
    return TraceSettings.isEnabled(context) ? new NavigationTraceRecorder(context.getApplicationContext()) : null;
  }

  public void add(@NonNull Location location)
  {
    mTrace.add(new NavigationTrace.Point(location.getLatitude(), location.getLongitude(), location.getAltitude(),
                                         location.hasAltitude(), location.getTime()));
  }

  /** Saves the trace and schedules its upload. The recorder must not be used after this call. */
  public void finish()
  {
    if (mTrace.size() < MIN_POINTS || !TraceSettings.isEnabled(mContext))
      return;

    final Date start = new Date(mTrace.getStartTimeMs());
    final Date end = new Date(mTrace.getEndTimeMs());
    final String mode = mContext.getString(getModeName(mRouter));
    final String date = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(start);
    final String title = mContext.getString(R.string.osm_trace_title, mode, mFrom, mTo, date);
    final DateFormat time = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
    final long minutes = Math.round((end.getTime() - start.getTime()) / 60000.0);
    final String details =
        mContext.getString(R.string.osm_trace_description, mode, mFrom, mTo,
                           StringUtils.nativeFormatDistance(mTrace.getDistanceM()).toString(mContext),
                           mContext.getString(R.string.osm_trace_duration, minutes / 60, minutes % 60),
                           time.format(start), time.format(end));
    // OSM has no separate title, the description is shown as the name of a trace.
    final String description = OsmTraceApi.limitDescription(title + "\n" + details);

    ThreadPool.getStorage().execute(() -> {
      try
      {
        TraceSettings.getQueue(mContext).add(mTrace, title, description);
        TraceUploadWork.enqueue(mContext, false /* now */);
      }
      catch (IOException e)
      {
        Logger.e(TAG, "Can't save the trace", e);
      }
    });
  }

  @NonNull
  private String getName(@Nullable MapObject point)
  {
    if (point == null || point.isMyPosition())
      return mContext.getString(app.organicmaps.sdk.R.string.core_my_position);
    final String title = point.getTitle();
    return title.isEmpty() ? mContext.getString(R.string.osm_trace_unnamed_place) : title;
  }

  private static int getModeName(@NonNull Router router)
  {
    return switch (router)
    {
      case Pedestrian -> R.string.osm_trace_mode_walking;
      case Bicycle -> R.string.osm_trace_mode_cycling;
      case Transit -> R.string.osm_trace_mode_transit;
      default -> R.string.osm_trace_mode_driving;
    };
  }
}
