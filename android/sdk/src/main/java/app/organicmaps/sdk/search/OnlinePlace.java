package app.organicmaps.sdk.search;

import androidx.annotation.NonNull;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Place from a Photon server.
 *
 * @param osmId type and id of the OSM object, for example "node(1)".
 * @param key   key of the main OSM tag, for example "amenity".
 */
public record OnlinePlace(double lat, double lon, @NonNull String osmId, @NonNull String key, @NonNull String value,
                          @NonNull String name, @NonNull String address, @NonNull String region)
{
  @NonNull
  static List<OnlinePlace> parse(@NonNull String json) throws JSONException
  {
    final JSONArray features = new JSONObject(json).getJSONArray("features");
    final List<OnlinePlace> res = new ArrayList<>();
    for (int i = 0; i < features.length(); i++)
    {
      final JSONObject feature = features.getJSONObject(i);
      final JSONObject properties = feature.getJSONObject("properties");
      final JSONArray coordinates = feature.getJSONObject("geometry").getJSONArray("coordinates");
      final String house = properties.optString("housenumber");
      final String street = properties.optString("street");
      final String name = properties.optString("name");
      final String address = join(" ", street, house);
      final OnlinePlace place = new OnlinePlace(
          coordinates.getDouble(1), coordinates.getDouble(0), getOsmId(properties), properties.optString("osm_key"),
          properties.optString("osm_value"), name.isEmpty() ? address : name, name.isEmpty() ? "" : address,
          join(", ", properties.optString("district"), properties.optString("city"), properties.optString("state"),
               properties.optString("country")));
      // An object with several types is returned several times.
      if (!place.name.isEmpty() && !contains(res, place))
        res.add(place);
    }
    return res;
  }

  private static boolean contains(@NonNull List<OnlinePlace> places, @NonNull OnlinePlace place)
  {
    for (OnlinePlace other : places)
      if (other.osmId.equals(place.osmId))
        return true;
    return false;
  }

  @NonNull
  private static String getOsmId(@NonNull JSONObject properties)
  {
    final String type = switch (properties.optString("osm_type"))
    {
      case "N" -> "node";
      case "W" -> "way";
      default -> "relation";
    };
    return type + "(" + properties.optLong("osm_id") + ")";
  }

  @NonNull
  private static String join(@NonNull String delimiter, @NonNull String... parts)
  {
    final List<String> res = new ArrayList<>();
    for (String part : parts)
      if (part != null && !part.isEmpty() && !res.contains(part))
        res.add(part);
    return String.join(delimiter, res);
  }

  @NonNull
  String getFullAddress()
  {
    return join(", ", address, region);
  }

  /** @return true if it is the same place in a downloaded map. */
  boolean isSame(@NonNull SearchResult result)
  {
    // About 100 meters.
    final double maxDiff = 0.001;
    return result.type == SearchResult.TYPE_RESULT && Math.abs(result.lat - lat) < maxDiff
        && Math.abs(result.lon - lon) < maxDiff && hasName(result.name);
  }

  boolean hasName(@NonNull String other)
  {
    return !other.isEmpty() && (name.contains(other) || other.contains(name));
  }
}
