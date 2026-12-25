package app.organicmaps.settings;

import androidx.annotation.NonNull;
import androidx.annotation.StringRes;
import app.organicmaps.R;

/// Free servers which do not need API keys. Attributions are required by their licenses.
public enum OnlineMapSource
{
  OPEN_FREE_MAP("https://tiles.openfreemap.org/planet", R.string.openfreemap, R.string.attribution_openfreemap),
  VERSA_TILES("https://tiles.versatiles.org/tiles/osm/tiles.json", R.string.versatiles,
              R.string.attribution_versatiles),
  CUSTOM("", R.string.online_map_custom, R.string.attribution_openmaptiles);

  @NonNull
  public final String url;
  @StringRes
  public final int title;
  @StringRes
  public final int attribution;

  OnlineMapSource(@NonNull String url, @StringRes int title, @StringRes int attribution)
  {
    this.url = url;
    this.title = title;
    this.attribution = attribution;
  }

  @NonNull
  public static OnlineMapSource fromUrl(@NonNull String url)
  {
    for (OnlineMapSource source : values())
      if (source.url.equals(url))
        return source;
    return CUSTOM;
  }
}
