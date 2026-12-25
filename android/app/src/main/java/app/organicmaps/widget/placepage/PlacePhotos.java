package app.organicmaps.widget.placepage;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.text.TextUtils;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;
import app.organicmaps.BuildConfig;
import app.organicmaps.sdk.bookmarks.data.MapObject;
import app.organicmaps.sdk.bookmarks.data.Metadata;
import app.organicmaps.sdk.util.log.Logger;
import app.organicmaps.util.Utils;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Finds photos of a place: added by the user, from Wikimedia Commons, Wikipedia, Wikidata, Panoramax and by the image
 * tag of OpenStreetMap.
 */
public final class PlacePhotos
{
  private static final String COMMONS_API = "https://commons.wikimedia.org/w/api.php";
  private static final String COMMONS_PAGE = "https://commons.wikimedia.org/wiki/";
  private static final String WIKIDATA_API = "https://www.wikidata.org/w/api.php";
  private static final String OVERPASS_API = "https://overpass-api.de/api/interpreter";
  private static final String PANORAMAX_API = "https://api.panoramax.xyz/api/pictures/";

  private static final int TIMEOUT_MS = 15_000;
  private static final int MAX_PHOTOS = 10;
  private static final int MAX_BYTES = 10 * 1024 * 1024;
  private static final int MAX_BITMAP_SIDE = 1024;
  private static final int THUMBNAIL_WIDTH = 640;
  private static final int SEARCH_RADIUS_M = 50;

  /**
   * @param url address of the picture, or null if the photo is stored on the device.
   * @param page web page with details.
   * @param credit author and license, they have to be shown for most of the photos.
   */
  public record Photo(@Nullable String url, @Nullable String page, @NonNull String credit, @Nullable File file) {}

  private PlacePhotos() {}

  @NonNull
  private static File getDirectory(@NonNull Context context, @NonNull MapObject object)
  {
    // Ids of features are changed by updates of maps.
    final String place =
        String.format(Locale.ROOT, "%.4f_%.4f_%08x", object.getLat(), object.getLon(), object.getTitle().hashCode());
    return new File(new File(context.getFilesDir(), "photos"), place);
  }

  @NonNull
  public static List<Photo> getLocal(@NonNull Context context, @NonNull MapObject object)
  {
    final List<Photo> res = new ArrayList<>();
    final File[] files = getDirectory(context, object).listFiles((dir, name) -> name.endsWith(".jpg"));
    if (files != null)
      for (File file : files)
        res.add(new Photo(null, null, "", file));
    return res;
  }

  /**
   * Saves a reduced copy without EXIF, so the location and the camera are not kept.
   */
  @WorkerThread
  public static void addLocal(@NonNull Context context, @NonNull MapObject object, @NonNull Uri uri) throws IOException
  {
    final byte[] data;
    try (InputStream stream = context.getContentResolver().openInputStream(uri))
    {
      if (stream == null)
        throw new IOException("Can't open " + uri);
      data = read(stream, 4 * MAX_BYTES);
    }
    final Bitmap bitmap = rotate(decode(data), data);
    final File directory = getDirectory(context, object);
    if (!directory.isDirectory() && !directory.mkdirs())
      throw new IOException("Can't create " + directory);
    try (FileOutputStream output = new FileOutputStream(new File(directory, System.currentTimeMillis() + ".jpg")))
    {
      bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output);
    }
  }

  /// The orientation is stored in EXIF only.
  @NonNull
  private static Bitmap rotate(@NonNull Bitmap bitmap, @NonNull byte[] data) throws IOException
  {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N)
      return bitmap;
    final int orientation = new ExifInterface(new ByteArrayInputStream(data))
                                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
    final int degrees = switch (orientation)
    {
      case ExifInterface.ORIENTATION_ROTATE_90 -> 90;
      case ExifInterface.ORIENTATION_ROTATE_180 -> 180;
      case ExifInterface.ORIENTATION_ROTATE_270 -> 270;
      default -> 0;
    };
    if (degrees == 0)
      return bitmap;
    final Matrix matrix = new Matrix();
    matrix.postRotate(degrees);
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
  }

  @WorkerThread
  @NonNull
  public static List<Photo> findOnline(@NonNull MapObject object)
  {
    final Set<String> files = new LinkedHashSet<>();
    final List<Photo> res = new ArrayList<>();
    addCommons(getTag(object, Metadata.MetadataType.FMD_WIKIMEDIA_COMMONS), files, res);
    addPanoramax(object.getMetadata(Metadata.MetadataType.FMD_PANORAMAX), res);
    attempt(() -> addWikipedia(object.getMetadata(Metadata.MetadataType.FMD_WIKIPEDIA), files));
    // The tags image and wikidata are not stored in offline maps.
    if (files.isEmpty() && res.isEmpty() && !TextUtils.isEmpty(object.getTitle()))
      attempt(() -> addFromOsm(object, files, res));
    if (!files.isEmpty())
      attempt(() -> addCommonsPhotos("&titles=" + encode(TextUtils.join("|", files)), res));
    return res.size() > MAX_PHOTOS ? res.subList(0, MAX_PHOTOS) : res;
  }

  @WorkerThread
  @NonNull
  public static Bitmap load(@NonNull Photo photo) throws IOException
  {
    if (photo.file != null)
    {
      final Bitmap bitmap = BitmapFactory.decodeFile(photo.file.getPath());
      if (bitmap == null)
        throw new IOException("Can't decode " + photo.file);
      return bitmap;
    }
    return decode(download(photo.url, null));
  }

  private interface Request
  {
    void run() throws IOException, JSONException;
  }

  /// One unavailable service should not hide photos from the others.
  private static void attempt(@NonNull Request request)
  {
    try
    {
      request.run();
    }
    catch (IOException | JSONException e)
    {
      Logger.w("PlacePhotos", "Can't get photos", e);
    }
  }

  /// The core returns a link instead of the value of the tag.
  @NonNull
  private static String getTag(@NonNull MapObject object, @NonNull Metadata.MetadataType type)
  {
    return getCommonsTitle(object.getMetadata(type));
  }

  @NonNull
  static String getCommonsTitle(@Nullable String value)
  {
    if (value == null)
      return "";
    if (value.startsWith(COMMONS_PAGE))
      value = Uri.decode(value.substring(COMMONS_PAGE.length()));
    final int fragment = value.indexOf("#/media/");
    return (fragment < 0 ? value : value.substring(0, fragment)).replace('_', ' ');
  }

  private static void addCommons(@NonNull String title, @NonNull Set<String> files, @NonNull List<Photo> res)
  {
    if (title.startsWith("File:"))
      files.add(title);
    else if (title.startsWith("Category:"))
      attempt(()
                  -> addCommonsPhotos(
                      "&generator=categorymembers&gcmtype=file&gcmlimit=" + MAX_PHOTOS + "&gcmtitle=" + encode(title),
                      res));
  }

  private static void addPanoramax(@Nullable String id, @NonNull List<Photo> res)
  {
    if (id == null || !id.matches("[0-9a-f-]{36}.*"))
      return;
    final String picture = id.substring(0, 36);
    res.add(new Photo(PANORAMAX_API + picture + "/sd.jpg", "https://api.panoramax.xyz/#focus=pic&pic=" + picture,
                      "Panoramax", null));
  }

  private static void addWikipedia(@Nullable String link, @NonNull Set<String> files) throws IOException, JSONException
  {
    if (TextUtils.isEmpty(link))
      return;
    final Uri uri = Uri.parse(link);
    final String title = uri.getLastPathSegment();
    if (title == null || uri.getHost() == null || !uri.getHost().endsWith(".wikipedia.org"))
      return;
    final JSONArray pages =
        getPages("https://" + uri.getHost() + "/w/api.php?action=query&format=json&formatversion=2&redirects=1"
                 + "&prop=pageimages&piprop=name&pilicense=free&titles=" + encode(title));
    for (int i = 0; i < pages.length(); i++)
    {
      final String image = pages.getJSONObject(i).optString("pageimage");
      if (!image.isEmpty())
        files.add("File:" + image.replace('_', ' '));
    }
  }

  private static void addWikidata(@NonNull String id, @NonNull Set<String> files) throws IOException, JSONException
  {
    if (!id.matches("Q\\d+"))
      return;
    final JSONObject claims = getJson(WIKIDATA_API + "?action=wbgetclaims&format=json&property=P18&entity=" + id, null)
                                  .getJSONObject("claims");
    final JSONArray images = claims.optJSONArray("P18");
    for (int i = 0; images != null && i < images.length(); i++)
    {
      final JSONObject value = images.getJSONObject(i).getJSONObject("mainsnak").optJSONObject("datavalue");
      if (value != null)
        files.add("File:" + value.getString("value"));
    }
  }

  private static void addFromOsm(@NonNull MapObject object, @NonNull Set<String> files, @NonNull List<Photo> res)
      throws IOException, JSONException
  {
    final String query = String.format(Locale.ROOT,
                                       "[out:json][timeout:10];nwr(around:%d,%.5f,%.5f)[name][~\"^(image|wikidata|"
                                       + "wikimedia_commons|panoramax)$\"~\".\"];"
                                           + "out tags 30;",
                                       SEARCH_RADIUS_M, object.getLat(), object.getLon());
    final JSONArray elements = getJson(OVERPASS_API, "data=" + encode(query)).getJSONArray("elements");
    for (int i = 0; i < elements.length(); i++)
    {
      final JSONObject tags = elements.getJSONObject(i).getJSONObject("tags");
      if (!hasName(tags, object.getTitle()))
        continue;
      addCommons(getCommonsTitle(tags.optString("wikimedia_commons")), files, res);
      addPanoramax(tags.optString("panoramax"), res);
      addWikidata(tags.optString("wikidata"), files);
      final String image = tags.optString("image");
      if (image.startsWith(COMMONS_PAGE) || image.startsWith("File:"))
        addCommons(getCommonsTitle(image), files, res);
      else if (image.startsWith("https://"))
        res.add(new Photo(image, image, Uri.parse(image).getHost(), null));
      return;
    }
  }

  static boolean hasName(@NonNull JSONObject tags, @NonNull String name)
  {
    for (Iterator<String> it = tags.keys(); it.hasNext();)
    {
      final String key = it.next();
      if ((key.equals("name") || key.startsWith("name:")) && name.equals(tags.optString(key)))
        return true;
    }
    return false;
  }

  private static void addCommonsPhotos(@NonNull String parameters, @NonNull List<Photo> res)
      throws IOException, JSONException
  {
    final JSONArray pages =
        getPages(COMMONS_API + "?action=query&format=json&formatversion=2&prop=imageinfo&iiprop=url|mime|extmetadata"
                 + "&iiextmetadatafilter=Artist|LicenseShortName&iiurlwidth=" + THUMBNAIL_WIDTH + parameters);
    for (int i = 0; i < pages.length(); i++)
    {
      final JSONArray infos = pages.getJSONObject(i).optJSONArray("imageinfo");
      if (infos == null || infos.length() == 0)
        continue;
      final JSONObject info = infos.getJSONObject(0);
      if (!info.optString("mime").startsWith("image/") || !info.has("thumburl"))
        continue;
      final JSONObject metadata = info.optJSONObject("extmetadata");
      final String author = getMetadata(metadata, "Artist");
      final String license = getMetadata(metadata, "LicenseShortName");
      res.add(new Photo(info.getString("thumburl"), info.optString("descriptionurl"),
                        author.isEmpty() ? license : author + ", " + license, null));
    }
  }

  @NonNull
  private static String getMetadata(@Nullable JSONObject metadata, @NonNull String key)
  {
    final JSONObject value = metadata == null ? null : metadata.optJSONObject(key);
    return value == null ? "" : Utils.fromHtml(value.optString("value")).toString().trim();
  }

  @NonNull
  private static JSONArray getPages(@NonNull String url) throws IOException, JSONException
  {
    final JSONObject query = getJson(url, null).optJSONObject("query");
    final JSONArray pages = query == null ? null : query.optJSONArray("pages");
    return pages == null ? new JSONArray() : pages;
  }

  @NonNull
  private static JSONObject getJson(@NonNull String url, @Nullable String body) throws IOException, JSONException
  {
    return new JSONObject(new String(download(url, body), StandardCharsets.UTF_8));
  }

  @NonNull
  private static String encode(@NonNull String text)
  {
    return Uri.encode(text);
  }

  @NonNull
  private static byte[] download(@NonNull String url, @Nullable String body) throws IOException
  {
    final HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
    try
    {
      connection.setConnectTimeout(TIMEOUT_MS);
      connection.setReadTimeout(TIMEOUT_MS);
      // Wikimedia and Overpass block requests without a contact.
      connection.setRequestProperty("User-Agent",
                                    "ccosm/" + BuildConfig.VERSION_NAME + " (https://github.com/koharachan/ccosm)");
      if (body != null)
      {
        connection.setDoOutput(true);
        connection.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
      }
      if (connection.getResponseCode() != HttpURLConnection.HTTP_OK)
        throw new IOException("HTTP " + connection.getResponseCode() + " for " + connection.getURL().getHost());
      return read(connection.getInputStream(), MAX_BYTES);
    }
    finally
    {
      connection.disconnect();
    }
  }

  @NonNull
  private static byte[] read(@NonNull InputStream stream, int limit) throws IOException
  {
    final ByteArrayOutputStream output = new ByteArrayOutputStream();
    final byte[] buffer = new byte[16 * 1024];
    for (int count; (count = stream.read(buffer)) > 0;)
    {
      output.write(buffer, 0, count);
      if (output.size() > limit)
        throw new IOException("The file is too large");
    }
    return output.toByteArray();
  }

  @NonNull
  private static Bitmap decode(@NonNull byte[] data) throws IOException
  {
    final BitmapFactory.Options options = new BitmapFactory.Options();
    options.inJustDecodeBounds = true;
    BitmapFactory.decodeByteArray(data, 0, data.length, options);
    options.inSampleSize = Math.max(1, Math.max(options.outWidth, options.outHeight) / MAX_BITMAP_SIDE);
    options.inJustDecodeBounds = false;
    final Bitmap bitmap = BitmapFactory.decodeByteArray(data, 0, data.length, options);
    if (bitmap == null)
      throw new IOException("Can't decode the picture");
    return bitmap;
  }
}
