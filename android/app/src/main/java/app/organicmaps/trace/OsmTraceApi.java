package app.organicmaps.trace;

import androidx.annotation.NonNull;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** https://wiki.openstreetmap.org/wiki/API_v0.6#Create:_POST_/api/0.6/gpx/create */
final class OsmTraceApi
{
  static final String CREATE_PATH = "/api/0.6/gpx/create";
  static final int MAX_DESCRIPTION_LENGTH = 255;
  private static final int TIMEOUT_MS = 60_000;

  private OsmTraceApi() {}

  @NonNull
  static String limitDescription(@NonNull String s)
  {
    if (s.codePointCount(0, s.length()) <= MAX_DESCRIPTION_LENGTH)
      return s;
    return s.substring(0, s.offsetByCodePoints(0, MAX_DESCRIPTION_LENGTH - 1)) + "…";
  }

  static boolean isTemporaryError(int code)
  {
    return code >= 500 || code == HttpURLConnection.HTTP_CLIENT_TIMEOUT || code == 429 /* Too Many Requests */;
  }

  /** @return HTTP status code. */
  static int upload(@NonNull String url, @NonNull String token, @NonNull File gpx, @NonNull String description,
                    @NonNull String visibility) throws IOException
  {
    final String boundary = "----" + UUID.randomUUID();
    final HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
    try
    {
      connection.setConnectTimeout(TIMEOUT_MS);
      connection.setReadTimeout(TIMEOUT_MS);
      connection.setRequestMethod("POST");
      connection.setDoOutput(true);
      connection.setChunkedStreamingMode(0);
      connection.setInstanceFollowRedirects(false);
      connection.setRequestProperty("Authorization", "Bearer " + token);
      connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
      try (OutputStream out = connection.getOutputStream())
      {
        writeField(out, boundary, "description", description);
        writeField(out, boundary, "tags", "navigation");
        writeField(out, boundary, "visibility", visibility);
        write(out, "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + gpx.getName()
                       + "\"\r\nContent-Type: application/gpx+xml\r\n\r\n");
        try (InputStream in = new FileInputStream(gpx))
        {
          final byte[] buffer = new byte[8192];
          for (int n = in.read(buffer); n > 0; n = in.read(buffer))
            out.write(buffer, 0, n);
        }
        write(out, "\r\n--" + boundary + "--\r\n");
      }
      return connection.getResponseCode();
    }
    finally
    {
      connection.disconnect();
    }
  }

  private static void writeField(@NonNull OutputStream out, @NonNull String boundary, @NonNull String name,
                                 @NonNull String value) throws IOException
  {
    write(out, "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n");
  }

  private static void write(@NonNull OutputStream out, @NonNull String s) throws IOException
  {
    out.write(s.getBytes(StandardCharsets.UTF_8));
  }
}
