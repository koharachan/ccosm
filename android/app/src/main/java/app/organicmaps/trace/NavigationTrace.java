package app.organicmaps.trace;

import androidx.annotation.NonNull;
import java.io.IOException;
import java.io.Writer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/** GPS points recorded during one navigation. */
final class NavigationTrace
{
  record Point(double lat, double lon, double altitude, boolean hasAltitude, long timeMs) {}

  private static final double EARTH_RADIUS_M = 6371000.0;

  @NonNull
  private final List<Point> mPoints = new ArrayList<>();
  private double mDistanceM;

  void add(@NonNull Point point)
  {
    if (!mPoints.isEmpty())
    {
      final Point last = mPoints.get(mPoints.size() - 1);
      // OSM requires increasing timestamps.
      if (point.timeMs <= last.timeMs)
        return;
      mDistanceM += distance(last, point);
    }
    mPoints.add(point);
  }

  int size()
  {
    return mPoints.size();
  }

  double getDistanceM()
  {
    return mDistanceM;
  }

  long getStartTimeMs()
  {
    return mPoints.get(0).timeMs;
  }

  long getEndTimeMs()
  {
    return mPoints.get(mPoints.size() - 1).timeMs;
  }

  void writeGpx(@NonNull Writer out, @NonNull String title, @NonNull String description) throws IOException
  {
    final SimpleDateFormat time = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
    time.setTimeZone(TimeZone.getTimeZone("UTC"));

    out.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
              + "<gpx version=\"1.1\" creator=\"CoMaps\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n"
              + "<metadata><name>" + escape(title) + "</name><desc>" + escape(description) + "</desc></metadata>\n"
              + "<trk><name>" + escape(title) + "</name><trkseg>\n");
    for (Point p : mPoints)
    {
      out.write(String.format(Locale.US, "<trkpt lat=\"%.7f\" lon=\"%.7f\">", p.lat, p.lon));
      if (p.hasAltitude)
        out.write(String.format(Locale.US, "<ele>%.1f</ele>", p.altitude));
      out.write("<time>" + time.format(new Date(p.timeMs)) + "</time></trkpt>\n");
    }
    out.write("</trkseg></trk>\n</gpx>\n");
  }

  @NonNull
  private static String escape(@NonNull String s)
  {
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }

  private static double distance(@NonNull Point a, @NonNull Point b)
  {
    final double sinLat = Math.sin(Math.toRadians(b.lat - a.lat) / 2);
    final double sinLon = Math.sin(Math.toRadians(b.lon - a.lon) / 2);
    final double h =
        sinLat * sinLat + Math.cos(Math.toRadians(a.lat)) * Math.cos(Math.toRadians(b.lat)) * sinLon * sinLon;
    return 2 * EARTH_RADIUS_M * Math.asin(Math.min(1.0, Math.sqrt(h)));
  }
}
