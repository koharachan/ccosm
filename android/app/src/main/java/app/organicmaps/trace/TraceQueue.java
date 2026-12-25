package app.organicmaps.trace;

import androidx.annotation.NonNull;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

/** Traces which are not uploaded yet: a GPX file and its description, stored in the app's private directory. */
final class TraceQueue
{
  record Entry(@NonNull File gpx, @NonNull String description)
  {
    void delete()
    {
      gpx.delete();
      metaFile(gpx).delete();
    }
  }

  private static final String KEY_DESCRIPTION = "description";

  @NonNull
  private final File mDir;

  TraceQueue(@NonNull File dir)
  {
    mDir = dir;
  }

  void add(@NonNull NavigationTrace trace, @NonNull String title, @NonNull String description) throws IOException
  {
    if (!mDir.isDirectory() && !mDir.mkdirs())
      throw new IOException("Can't create " + mDir);

    final File gpx = new File(mDir, "navigation_" + trace.getStartTimeMs() + ".gpx");
    final File tmp = new File(gpx.getPath() + ".tmp");
    try (Writer out = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8))
    {
      trace.writeGpx(out, title, description);
    }
    final Properties meta = new Properties();
    meta.setProperty(KEY_DESCRIPTION, description);
    try (OutputStream out = new FileOutputStream(metaFile(gpx)))
    {
      meta.store(out, null);
    }
    // The entry becomes visible only when it is complete.
    if (!tmp.renameTo(gpx))
      throw new IOException("Can't rename " + tmp);
  }

  @NonNull
  List<Entry> getAll() throws IOException
  {
    final List<Entry> result = new ArrayList<>();
    final File[] files = mDir.listFiles((dir, name) -> name.endsWith(".gpx"));
    if (files == null)
      return result;
    Arrays.sort(files);
    for (File gpx : files)
    {
      final Properties meta = new Properties();
      try (InputStream in = new FileInputStream(metaFile(gpx)))
      {
        meta.load(in);
      }
      result.add(new Entry(gpx, meta.getProperty(KEY_DESCRIPTION, "")));
    }
    return result;
  }

  int size()
  {
    final String[] files = mDir.list((dir, name) -> name.endsWith(".gpx"));
    return files == null ? 0 : files.length;
  }

  @NonNull
  private static File metaFile(@NonNull File gpx)
  {
    return new File(gpx.getPath() + ".properties");
  }
}
