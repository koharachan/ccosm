package app.organicmaps.sdk.search;

import android.content.Context;
import android.location.Location;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.Framework;
import app.organicmaps.sdk.bookmarks.data.FeatureId;
import app.organicmaps.sdk.util.Distance;
import app.organicmaps.sdk.util.Language;
import app.organicmaps.sdk.util.StringUtils;
import app.organicmaps.sdk.util.concurrency.UiThread;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.chromium.base.ObserverList;

public enum SearchEngine implements SearchListener, MapSearchListener,
                                    BookmarkSearchListener
{
  INSTANCE;

  public static final long ALL_BOOKMARK_CATEGORIES = -1L;

  // Query, which results are shown on the map.
  @Nullable
  private String mQuery;

  // Results of the last search from downloaded maps and from the online service. They are used in the UI thread only.
  private long mTimestamp;
  private boolean mIsOfflineRunning;
  private boolean mIsOnlineRunning;
  @NonNull
  private SearchResult[] mOfflineResults = new SearchResult[0];
  @NonNull
  private List<OnlinePlace> mOnlinePlaces = Collections.emptyList();
  // Displayed items are OnlinePlace or indexes of offline results.
  @NonNull
  private List<Object> mDisplayed = Collections.emptyList();
  private double mLat;
  private double mLon;

  @Override
  public void onResultsUpdate(@NonNull final SearchResult[] results, final long timestamp)
  {
    UiThread.run(() -> {
      if (timestamp != mTimestamp)
        return;
      mOfflineResults = results;
      notifyResults();
    });
  }

  @Override
  public void onResultsEnd(final long timestamp)
  {
    UiThread.run(() -> {
      if (timestamp != mTimestamp)
        return;
      mIsOfflineRunning = false;
      notifyEnd();
    });
  }

  private void onPlaces(@NonNull List<OnlinePlace> places, long timestamp)
  {
    if (timestamp != mTimestamp)
      return;
    mOnlinePlaces = places;
    mIsOnlineRunning = false;
    if (!places.isEmpty())
      notifyResults();
    notifyEnd();
  }

  private void notifyEnd()
  {
    if (mIsOfflineRunning || mIsOnlineRunning)
      return;
    for (SearchListener listener : mListeners)
      listener.onResultsEnd(mTimestamp);
  }

  /// Places from downloaded maps have more details, so they replace the same online places.
  private void notifyResults()
  {
    final List<SearchResult> results = new ArrayList<>();
    final List<Object> displayed = new ArrayList<>();
    final Set<Integer> used = new HashSet<>();
    for (OnlinePlace place : mOnlinePlaces)
    {
      int same = -1;
      for (int i = 0; i < mOfflineResults.length && same < 0; i++)
        if (place.isSame(mOfflineResults[i]))
          same = i;
      if (same >= 0 && !used.add(same))
        continue;
      displayed.add(same >= 0 ? same : place);
      results.add(same >= 0 ? mOfflineResults[same] : toResult(place));
    }
    // Suggestions are always at the beginning.
    int suggests = 0;
    for (int i = 0; i < mOfflineResults.length; i++)
    {
      if (used.contains(i))
        continue;
      final boolean isSuggest = mOfflineResults[i].type != SearchResult.TYPE_RESULT;
      final int position = isSuggest ? suggests++ : results.size();
      results.add(position, mOfflineResults[i]);
      displayed.add(position, i);
    }
    mDisplayed = displayed;
    final SearchResult[] array = results.toArray(new SearchResult[0]);
    for (SearchListener listener : mListeners)
      listener.onResultsUpdate(array, mTimestamp);
  }

  @NonNull
  private SearchResult toResult(@NonNull OnlinePlace place)
  {
    final float[] meters = new float[1];
    if (mLat != 0 || mLon != 0)
      Location.distanceBetween(mLat, mLon, place.lat(), place.lon(), meters);
    final Distance distance = StringUtils.nativeFormatDistance(meters[0]);
    final String type = nativeGetTypeName(place.key(), place.value());
    final SearchResult.Description description =
        new SearchResult.Description(FeatureId.EMPTY, type, place.getFullAddress(),
                                     mLat != 0 || mLon != 0 ? distance : new Distance(0, "", (byte) 0), type,
                                     place.name(), "", SearchResult.OPEN_NOW_UNKNOWN, 0, 0, false);
    return new SearchResult(place.name(), description, place.lat(), place.lon(), new int[] {}, new int[] {},
                            Popularity.defaultInstance());
  }

  /// @return false if there is no connection or online services are disabled.
  private boolean startOnlineSearch(@NonNull String query, boolean isCategory, @NonNull String locale, double lat,
                                    double lon, @NonNull OnlineSearch.Listener listener)
  {
    OnlineSearch.cancel();
    if (query.trim().isEmpty() || !OnlineSearch.isOnline())
      return false;
    final String[] tags = isCategory ? nativeGetCategoryTags(query, locale) : new String[0];
    OnlineSearch.search(query, tags, lat, lon, listener);
    return true;
  }

  private void resetResults(long timestamp)
  {
    mTimestamp = timestamp;
    mOfflineResults = new SearchResult[0];
    mOnlinePlaces = Collections.emptyList();
    mDisplayed = Collections.emptyList();
    mIsOfflineRunning = false;
    mIsOnlineRunning = false;
  }

  private void showOnMap(@NonNull List<OnlinePlace> places)
  {
    final double[] latLons = new double[places.size() * 2];
    final String[] names = new String[places.size()];
    final String[] tags = new String[places.size() * 2];
    for (int i = 0; i < places.size(); i++)
    {
      final OnlinePlace place = places.get(i);
      latLons[2 * i] = place.lat();
      latLons[2 * i + 1] = place.lon();
      names[i] = place.name();
      tags[2 * i] = place.key();
      tags[2 * i + 1] = place.value();
    }
    nativeSetMapResults(latLons, names, tags);
  }

  @Override
  public void onMapSearchResults(@NonNull final MapSearchListener.Result[] results, final long timestamp,
                                 final boolean isLast)
  {
    UiThread.run(() -> {
      for (MapSearchListener listener : mMapListeners)
        listener.onMapSearchResults(results, timestamp, isLast);
    });
  }

  @Override
  public void onBookmarkSearchResultsUpdate(@Nullable final long[] bookmarkIds, final long timestamp)
  {
    UiThread.run(() -> {
      for (BookmarkSearchListener listener : mBookmarkListeners)
        listener.onBookmarkSearchResultsUpdate(bookmarkIds, timestamp);
    });
  }

  @Override
  public void onBookmarkSearchResultsEnd(@Nullable final long[] bookmarkIds, final long timestamp)
  {
    UiThread.run(() -> {
      for (BookmarkSearchListener listener : mBookmarkListeners)
        listener.onBookmarkSearchResultsEnd(bookmarkIds, timestamp);
    });
  }

  private final ObserverList<SearchListener> mListeners = new ObserverList<>();

  private final ObserverList<MapSearchListener> mMapListeners = new ObserverList<>();

  private final ObserverList<BookmarkSearchListener> mBookmarkListeners = new ObserverList<>();

  public void addListener(SearchListener listener)
  {
    mListeners.addObserver(listener);
  }

  public void removeListener(SearchListener listener)
  {
    mListeners.removeObserver(listener);
  }

  public void addMapListener(MapSearchListener listener)
  {
    mMapListeners.addObserver(listener);
  }

  public void removeMapListener(MapSearchListener listener)
  {
    mMapListeners.removeObserver(listener);
  }

  public void addBookmarkListener(BookmarkSearchListener listener)
  {
    mBookmarkListeners.addObserver(listener);
  }

  public void removeBookmarkListener(BookmarkSearchListener listener)
  {
    mBookmarkListeners.removeObserver(listener);
  }

  /**
   *
   * @param context
   * @param timestamp Search results are filtered according to it after multiple requests.
   * @return whether search was actually started.
   */
  @MainThread
  public boolean search(@NonNull Context context, @NonNull String query, boolean isCategory, long timestamp,
                        boolean hasLocation, double lat, double lon)
  {
    final String locale = Language.getKeyboardLocale(context);
    resetResults(timestamp);
    mLat = hasLocation ? lat : 0;
    mLon = hasLocation ? lon : 0;
    // Places near the center of the map are preferred, as well as in offline search.
    final double[] center = Framework.nativeGetScreenRectCenter();
    mIsOnlineRunning = startOnlineSearch(query, isCategory, locale, center[0], center[1],
                                         places -> onPlaces(places, timestamp));
    mIsOfflineRunning = nativeRunSearch(query.getBytes(StandardCharsets.UTF_8), isCategory, locale, timestamp,
                                        hasLocation, lat, lon);
    return mIsOfflineRunning || mIsOnlineRunning;
  }

  @MainThread
  public void searchInteractive(@NonNull String query, boolean isCategory, @NonNull String locale, long timestamp,
                                boolean isMapAndTable, boolean hasLocation, double lat, double lon)
  {
    resetResults(timestamp);
    mLat = hasLocation ? lat : 0;
    mLon = hasLocation ? lon : 0;
    final double[] center = Framework.nativeGetScreenRectCenter();
    mIsOnlineRunning = startOnlineSearch(query, isCategory, locale, center[0], center[1], places -> {
      if (timestamp != mTimestamp)
        return;
      if (!places.isEmpty())
      {
        // Marks from downloaded maps would replace online marks.
        nativeCancelInteractiveSearch();
        showOnMap(places);
      }
      if (isMapAndTable)
        onPlaces(places, timestamp);
    });
    mIsOfflineRunning = isMapAndTable;
    nativeRunInteractiveSearch(query.getBytes(StandardCharsets.UTF_8), isCategory, locale, timestamp, isMapAndTable,
                               hasLocation, lat, lon);
  }

  @MainThread
  public void searchInteractive(@NonNull String query, boolean isCategory, @NonNull String locale, long timestamp,
                                boolean isMapAndTable)
  {
    searchInteractive(query, isCategory, locale, timestamp, isMapAndTable, false, 0, 0);
  }

  @MainThread
  public void searchInteractive(@NonNull Context context, @NonNull String query, boolean isCategory, long timestamp,
                                boolean isMapAndTable)
  {
    searchInteractive(query, isCategory, Language.getKeyboardLocale(context), timestamp, isMapAndTable, false, 0, 0);
  }

  @MainThread
  public static void searchMaps(@NonNull Context context, @NonNull String query, long timestamp)
  {
    nativeRunSearchMaps(query.getBytes(StandardCharsets.UTF_8), Language.getKeyboardLocale(context), timestamp);
  }

  @MainThread
  public boolean searchInBookmarks(@NonNull String query, long categoryId, long timestamp)
  {
    return nativeRunSearchInBookmarks(query.getBytes(StandardCharsets.UTF_8), categoryId, timestamp);
  }

  @MainThread
  public boolean searchInBookmarks(@NonNull String query, long timestamp)
  {
    return nativeRunSearchInBookmarks(query.getBytes(StandardCharsets.UTF_8), ALL_BOOKMARK_CATEGORIES, timestamp);
  }

  public void setQuery(@Nullable String query)
  {
    mQuery = query;
  }

  @Nullable
  public String getQuery()
  {
    return mQuery;
  }

  @MainThread
  public void cancel()
  {
    cancelApiCall();
    cancelAllSearches();
  }

  @MainThread
  private static void cancelApiCall()
  {
    Framework.nativeClearApiPoints();
  }

  @MainThread
  public void cancelInteractiveSearch()
  {
    mQuery = "";
    OnlineSearch.cancel();
    nativeCancelInteractiveSearch();
  }

  @MainThread
  private void cancelAllSearches()
  {
    mQuery = "";
    OnlineSearch.cancel();
    nativeCancelAllSearches();
  }

  @MainThread
  public void showResult(int index)
  {
    mQuery = "";
    if (index >= mDisplayed.size())
      return;
    if (mDisplayed.get(index) instanceof OnlinePlace place)
    {
      showPlace(place, new String[] {place.key(), place.value()}, true);
      OnlineSearch.loadDetails(place, (details, tags) -> updatePlace(details, tags));
    }
    else
      nativeShowResult((Integer) mDisplayed.get(index));
  }

  // Place which was shown last, it is empty if the place page was closed.
  @Nullable
  private String mShownPlace;

  @NonNull
  private static String getPlaceId(double lat, double lon)
  {
    return String.format(Locale.ROOT, "%.5f,%.5f", lat, lon);
  }

  private void showPlace(@NonNull OnlinePlace place, @NonNull String[] tags, boolean moveMap)
  {
    mShownPlace = getPlaceId(place.lat(), place.lon());
    nativeShowPlace(place.lat(), place.lon(), place.name(), place.getFullAddress(), tags, moveMap);
  }

  private void updatePlace(@NonNull OnlinePlace place, @NonNull String[] tags)
  {
    if (getPlaceId(place.lat(), place.lon()).equals(mShownPlace))
      showPlace(place, tags, false);
  }

  /**
   * Loads details of the place selected on the online map.
   *
   * @param name empty if it is unknown.
   */
  @MainThread
  public void onPlaceSelected(double lat, double lon, @NonNull String name)
  {
    final String id = getPlaceId(lat, lon);
    if (id.equals(mShownPlace))
      return;
    mShownPlace = id;
    OnlineSearch.cancelDetails();
    if (OnlineSearch.isOnline())
      OnlineSearch.loadDetails(lat, lon, name, (details, tags) -> updatePlace(details, tags));
  }

  @MainThread
  public void onPlaceClosed()
  {
    mShownPlace = null;
    OnlineSearch.cancelDetails();
  }

  @MainThread
  public void updateViewportWithLastResults()
  {
    nativeUpdateViewportWithLastResults();
  }

  public void initialize(@NonNull Context context)
  {
    OnlineSearch.initialize(context);
    nativeInit();
  }

  private native void nativeInit();

  /** @param tags keys and values one by one, the first tag is the type of the place. */
  private static native void nativeShowPlace(double lat, double lon, String name, String address, String[] tags,
                                             boolean moveMap);

  private static native void nativeSetMapResults(double[] latLons, String[] names, String[] tags);

  private static native String nativeGetTypeName(String key, String value);

  /** @return OSM tags like "amenity:fuel", or an empty array if there is no such category. */
  private static native String[] nativeGetCategoryTags(String name, String locale);

  /**
   * @param bytes utf-8 formatted bytes of query.
   */
  private static native boolean nativeRunSearch(byte[] bytes, boolean isCategory, String language, long timestamp,
                                                boolean hasLocation, double lat, double lon);

  /**
   * @param bytes utf-8 formatted query bytes
   */
  private static native void nativeRunInteractiveSearch(byte[] bytes, boolean isCategory, String language,
                                                        long timestamp, boolean isMapAndTable, boolean hasLocation,
                                                        double lat, double lon);

  /**
   * @param bytes utf-8 formatted query bytes
   */
  private static native void nativeRunSearchMaps(byte[] bytes, String language, long timestamp);

  private static native boolean nativeRunSearchInBookmarks(byte[] bytes, long categoryId, long timestamp);

  private static native void nativeShowResult(int index);

  private static native void nativeCancelInteractiveSearch();

  private static native void nativeCancelEverywhereSearch();

  private static native void nativeCancelAllSearches();

  private static native void nativeUpdateViewportWithLastResults();
}
