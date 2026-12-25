package app.organicmaps.sdk.search;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;
import app.organicmaps.sdk.Framework;
import app.organicmaps.sdk.util.ConnectionState;
import app.organicmaps.sdk.util.concurrency.UiThread;
import app.organicmaps.sdk.util.log.Logger;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Finds places on a Photon server and their details on an Overpass server, so downloaded maps are not needed.
 * Requests are cached and there is no more than one request at the same time because the default servers are public.
 */
public final class OnlineSearch
{
  public static final String DEFAULT_URL = "https://photon.komoot.io";

  private static final String TAG = OnlineSearch.class.getSimpleName();
  private static final String OVERPASS_URL = "https://overpass-api.de/api/interpreter";
  private static final String USER_AGENT = "ccosm (+https://github.com/koharachan/ccosm)";
  private static final String PREFS = "online_search";
  private static final String KEY_URL = "url";
  private static final int TIMEOUT_MS = 10_000;
  private static final int MAX_BYTES = 4 * 1024 * 1024;
  private static final int MAX_RESULTS = 20;
  private static final int CATEGORY_RADIUS_KM = 10;
  private static final int CACHE_SIZE = 50;
  /// Users type faster than public servers allow to send requests.
  private static final long TYPING_DELAY_MS = 600;

  interface Listener
  {
    void onPlaces(@NonNull List<OnlinePlace> places);
  }

  private static final ExecutorService sSearchExecutor = Executors.newSingleThreadExecutor();
  private static final ExecutorService sDetailsExecutor = Executors.newSingleThreadExecutor();
  private static final Map<String, String> sCache =
      Collections.synchronizedMap(new LinkedHashMap<>(CACHE_SIZE, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Entry<String, String> eldest)
        {
          return size() > CACHE_SIZE;
        }
      });
  private static volatile String sUrl = DEFAULT_URL;
  @Nullable
  private static Future<?> sSearch;
  @Nullable
  private static Future<?> sDetails;

  private OnlineSearch() {}

  @NonNull
  private static SharedPreferences prefs(@NonNull Context context)
  {
    return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
  }

  static void initialize(@NonNull Context context)
  {
    sUrl = prefs(context).getString(KEY_URL, DEFAULT_URL);
  }

  @NonNull
  public static String getUrl()
  {
    return sUrl;
  }

  public static void setUrl(@NonNull Context context, @NonNull String url)
  {
    final String trimmed = url.trim().replaceAll("/+$", "");
    sUrl = trimmed.isEmpty() ? DEFAULT_URL : trimmed;
    sCache.clear();
    prefs(context).edit().putString(KEY_URL, sUrl).apply();
  }

  /** @return true if online maps, search and routing are used instead of downloaded maps. */
  public static boolean isOnline()
  {
    return Framework.nativeIsOnlineMapEnabled() && ConnectionState.INSTANCE.isConnected();
  }

  /**
   * @param tags     OSM tags like "amenity:fuel" to find places of the category near the point, or an empty array.
   * @param listener is called in the UI thread, also when nothing is found.
   */
  static void search(@NonNull String query, @NonNull String[] tags, double lat, double lon,
                     @NonNull Listener listener)
  {
    cancel();
    final StringBuilder url = new StringBuilder(sUrl);
    if (tags.length == 0)
      url.append("/api/?q=").append(Uri.encode(query.trim()));
    else
      url.append("/reverse?radius=").append(CATEGORY_RADIUS_KM);
    url.append("&limit=").append(MAX_RESULTS);
    if (lat != 0 || lon != 0)
      url.append("&lat=").append(round(lat)).append("&lon=").append(round(lon));
    for (String tag : tags)
      url.append("&osm_tag=").append(Uri.encode(tag));

    sSearch = sSearchExecutor.submit(() -> {
      List<OnlinePlace> places = new ArrayList<>();
      try
      {
        if (!sCache.containsKey(url.toString()))
          Thread.sleep(TYPING_DELAY_MS);
        places = OnlinePlace.parse(request(url.toString(), null));
      }
      catch (InterruptedException e)
      {
        return;
      }
      catch (IOException | JSONException e)
      {
        Logger.w(TAG, "Online search failed: " + e);
      }
      if (Thread.interrupted())
        return;
      final List<OnlinePlace> res = places;
      UiThread.run(() -> listener.onPlaces(res));
    });
  }

  static void cancel()
  {
    if (sSearch != null)
      sSearch.cancel(true);
    sSearch = null;
  }

  interface DetailsListener
  {
    /** @param tags keys and values one by one, the first tag is the type of the place. */
    void onDetails(@NonNull OnlinePlace place, @NonNull String[] tags);
  }

  /** Loads all tags of the place, the listener is called in the UI thread if there is something new. */
  static void loadDetails(@NonNull OnlinePlace place, @NonNull DetailsListener listener)
  {
    submitDetails(() -> loadTags(place, listener));
  }

  /** Finds the place by its name near the point and then loads its details. */
  static void loadDetails(double lat, double lon, @NonNull String name, @NonNull DetailsListener listener)
  {
    submitDetails(() -> {
      final String url = sUrl + "/reverse?radius=0.1&limit=10&lat=" + lat + "&lon=" + lon;
      for (OnlinePlace place : OnlinePlace.parse(request(url, null)))
      {
        if (!name.isEmpty() && !place.hasName(name))
          continue;
        final OnlinePlace res = name.isEmpty() ? place : new OnlinePlace(lat, lon, place.osmId(), place.key(),
                                                                       place.value(), name, place.address(),
                                                                       place.region());
        if (Thread.interrupted())
          return;
        UiThread.run(() -> listener.onDetails(res, new String[] {res.key(), res.value()}));
        loadTags(res, listener);
        return;
      }
    });
  }

  private interface Task
  {
    void run() throws IOException, JSONException;
  }

  private static void submitDetails(@NonNull Task task)
  {
    cancelDetails();
    sDetails = sDetailsExecutor.submit(() -> {
      try
      {
        task.run();
      }
      catch (IOException | JSONException e)
      {
        Logger.w(TAG, "Failed to load details: " + e);
      }
    });
  }

  static void cancelDetails()
  {
    if (sDetails != null)
      sDetails.cancel(true);
    sDetails = null;
  }

  @WorkerThread
  private static void loadTags(@NonNull OnlinePlace place, @NonNull DetailsListener listener)
      throws IOException, JSONException
  {
    final String[] tags = parseTags(
        request(OVERPASS_URL, "data=" + encode("[out:json][timeout:10];" + place.osmId() + ";out tags;")), place);
    if (tags.length > 2 && !Thread.interrupted())
      UiThread.run(() -> listener.onDetails(place, tags));
  }

  @NonNull
  static String[] parseTags(@NonNull String json, @NonNull OnlinePlace place) throws JSONException
  {
    final List<String> res = new ArrayList<>(List.of(place.key(), place.value()));
    final JSONArray elements = new JSONObject(json).getJSONArray("elements");
    if (elements.length() > 0)
    {
      final JSONObject tags = elements.getJSONObject(0).getJSONObject("tags");
      for (Iterator<String> it = tags.keys(); it.hasNext();)
      {
        final String key = it.next();
        if (key.equals(place.key()))
          continue;
        res.add(key);
        res.add(tags.getString(key));
      }
    }
    return res.toArray(new String[0]);
  }

  /// Exact location is not needed to sort results, and requests are cached better.
  private static double round(double coordinate)
  {
    return Math.round(coordinate * 1000) / 1000.0;
  }

  @NonNull
  private static String encode(@NonNull String value) throws IOException
  {
    return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
  }

  @WorkerThread
  @NonNull
  private static String request(@NonNull String url, @Nullable String body) throws IOException
  {
    final String key = body == null ? url : url + body;
    final String cached = sCache.get(key);
    if (cached != null)
      return cached;

    final HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
    try
    {
      connection.setConnectTimeout(TIMEOUT_MS);
      connection.setReadTimeout(TIMEOUT_MS);
      connection.setRequestProperty("User-Agent", USER_AGENT);
      if (body != null)
      {
        connection.setDoOutput(true);
        try (OutputStream output = connection.getOutputStream())
        {
          output.write(body.getBytes(StandardCharsets.UTF_8));
        }
      }
      if (connection.getResponseCode() != HttpURLConnection.HTTP_OK)
        throw new IOException("HTTP " + connection.getResponseCode() + " " + url);

      final ByteArrayOutputStream output = new ByteArrayOutputStream();
      try (InputStream input = connection.getInputStream())
      {
        final byte[] buffer = new byte[16 * 1024];
        int count;
        while ((count = input.read(buffer)) > 0)
        {
          output.write(buffer, 0, count);
          if (output.size() > MAX_BYTES)
            throw new IOException("Too long response");
        }
      }
      final String res = output.toString(StandardCharsets.UTF_8.name());
      sCache.put(key, res);
      return res;
    }
    finally
    {
      connection.disconnect();
    }
  }
}
