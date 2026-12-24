package app.organicmaps.trace;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import androidx.annotation.NonNull;
import app.organicmaps.sdk.editor.OsmOAuth;
import java.io.File;

/** Settings of the automatic upload of navigation traces to OpenStreetMap. */
public final class TraceSettings
{
  // The most conservative OSM option: anonymous, unordered points without timestamps.
  static final String DEFAULT_VISIBILITY = "private";

  private static final String PREFS = "osm_trace_upload";
  private static final String KEY_ENABLED = "enabled";
  private static final String KEY_VISIBILITY = "visibility";
  private static final String KEY_SCOPE_REQUESTED = "scope_requested";
  private static final String KEY_SCOPE_GRANTED = "scope_granted";

  private static final String SCOPE_PARAM = "scope";
  private static final String WRITE_GPX = "write_gpx";

  private TraceSettings() {}

  @NonNull
  private static SharedPreferences prefs(@NonNull Context context)
  {
    return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
  }

  public static boolean isEnabled(@NonNull Context context)
  {
    return prefs(context).getBoolean(KEY_ENABLED, false) && isPermitted(context);
  }

  static void setEnabled(@NonNull Context context, boolean enabled)
  {
    prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
  }

  /** @return true if the user is logged in to OSM and has allowed to upload traces. */
  static boolean isPermitted(@NonNull Context context)
  {
    return OsmOAuth.isAuthorized() && prefs(context).getBoolean(KEY_SCOPE_GRANTED, false);
  }

  static void revokePermission(@NonNull Context context)
  {
    prefs(context).edit().putBoolean(KEY_SCOPE_GRANTED, false).apply();
  }

  @NonNull
  static String getVisibility(@NonNull Context context)
  {
    return prefs(context).getString(KEY_VISIBILITY, DEFAULT_VISIBILITY);
  }

  static void setVisibility(@NonNull Context context, @NonNull String visibility)
  {
    prefs(context).edit().putString(KEY_VISIBILITY, visibility).apply();
  }

  /** Ordinary logins don't ask for the permission to upload traces. */
  @NonNull
  public static Uri getLoginUri(@NonNull Context context, boolean withTraceUpload)
  {
    prefs(context).edit().putBoolean(KEY_SCOPE_REQUESTED, withTraceUpload).apply();
    final Uri uri = Uri.parse(OsmOAuth.nativeGetOAuth2Url());
    if (!withTraceUpload)
      return uri;

    final Uri.Builder builder = uri.buildUpon().clearQuery();
    for (String name : uri.getQueryParameterNames())
    {
      final String value = uri.getQueryParameter(name);
      builder.appendQueryParameter(name, name.equals(SCOPE_PARAM) ? value + " " + WRITE_GPX : value);
    }
    return builder.build();
  }

  /** Turns the upload on if the login was started for it. */
  public static void onLoggedIn(@NonNull Context context)
  {
    final boolean requested = prefs(context).getBoolean(KEY_SCOPE_REQUESTED, false);
    final SharedPreferences.Editor editor =
        prefs(context).edit().putBoolean(KEY_SCOPE_GRANTED, requested).remove(KEY_SCOPE_REQUESTED);
    if (requested)
      editor.putBoolean(KEY_ENABLED, true);
    editor.apply();
  }

  @NonNull
  static TraceQueue getQueue(@NonNull Context context)
  {
    return new TraceQueue(new File(context.getFilesDir(), "osm_traces"));
  }
}
