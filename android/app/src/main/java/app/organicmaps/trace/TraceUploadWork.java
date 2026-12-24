package app.organicmaps.trace;

import android.content.Context;
import android.net.Uri;
import androidx.annotation.NonNull;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import app.organicmaps.sdk.editor.OsmOAuth;
import app.organicmaps.sdk.util.log.Logger;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.util.concurrent.TimeUnit;

/** Uploads all saved traces. Traces are deleted from the device only after OSM has accepted them. */
public class TraceUploadWork extends Worker
{
  private static final String TAG = TraceUploadWork.class.getSimpleName();
  private static final String NAME = "UploadOsmTraces";

  public TraceUploadWork(@NonNull Context context, @NonNull WorkerParameters params)
  {
    super(context, params);
  }

  /** @param now restarts the upload without waiting for the next scheduled retry. */
  public static void enqueue(@NonNull Context context, boolean now)
  {
    if (!TraceSettings.isEnabled(context) || TraceSettings.getQueue(context).size() == 0)
      return;

    final Constraints constraints =
        new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build();
    final OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(TraceUploadWork.class)
                                           .setConstraints(constraints)
                                           .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                                           .build();
    WorkManager.getInstance(context).enqueueUniqueWork(
        NAME, now ? ExistingWorkPolicy.REPLACE : ExistingWorkPolicy.APPEND_OR_REPLACE, request);
  }

  @NonNull
  @Override
  public Result doWork()
  {
    final Context context = getApplicationContext();
    boolean retry = false;
    try
    {
      final Uri server = Uri.parse(OsmOAuth.nativeGetOAuth2Url());
      final String url = server.getScheme() + "://" + server.getAuthority() + OsmTraceApi.CREATE_PATH;
      for (TraceQueue.Entry entry : TraceSettings.getQueue(context).getAll())
      {
        // The user could turn the upload off or log out in the meantime.
        if (isStopped() || !TraceSettings.isEnabled(context))
          return Result.success();

        final int code = OsmTraceApi.upload(url, OsmOAuth.getAuthToken(), entry.gpx(), entry.description(),
                                            TraceSettings.getVisibility(context));
        Logger.i(TAG, "Upload finished with HTTP code " + code);
        if (code == HttpURLConnection.HTTP_OK)
          entry.delete();
        else if (code == HttpURLConnection.HTTP_UNAUTHORIZED || code == HttpURLConnection.HTTP_FORBIDDEN)
        {
          // Traces stay on the device until the user logs in again.
          TraceSettings.revokePermission(context);
          return Result.failure();
        }
        else if (OsmTraceApi.isTemporaryError(code))
          retry = true;
      }
    }
    catch (IOException e)
    {
      Logger.w(TAG, "Upload failed", e);
      retry = true;
    }
    return retry ? Result.retry() : Result.success();
  }
}
