package app.organicmaps.sdk.sound;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;
import app.organicmaps.sdk.util.log.Logger;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.json.JSONException;

/**
 * Voice packs from assets/voices and packs imported by the user. An imported pack replaces the one from assets
 * with the same id.
 */
public final class VoicePacks
{
  private static final String TAG = VoicePacks.class.getSimpleName();

  public static final String BUILT_IN_ID = "default-zh";
  private static final String DIRECTORY = "voices";
  private static final String TEMPORARY = ".import";
  static final long MAX_UNPACKED_SIZE = 1024L * 1024 * 1024;
  private static final int MAX_FILES = 10_000;

  private VoicePacks() {}

  @NonNull
  private static File getRoot(@NonNull Context context)
  {
    return new File(context.getFilesDir(), DIRECTORY);
  }

  @NonNull
  public static List<VoicePack> getAll(@NonNull Context context)
  {
    // The default voice is the first one.
    final Map<String, VoicePack> packs = new LinkedHashMap<>();
    addPack(packs, loadAsset(context, BUILT_IN_ID));
    for (String name : getAssetNames(context))
      if (!BUILT_IN_ID.equals(name))
        addPack(packs, loadAsset(context, name));

    final File[] directories = getRoot(context).listFiles(File::isDirectory);
    if (directories != null)
    {
      Arrays.sort(directories);
      for (File directory : directories)
      {
        final VoicePack pack = directory.getName().startsWith(".") ? null : loadImported(directory);
        if (pack != null && !BUILT_IN_ID.equals(pack.id))
          packs.put(pack.id, pack);
      }
    }
    return new ArrayList<>(packs.values());
  }

  /**
   * @return null if there is no such pack, for example it was built into another version of the app.
   */
  @Nullable
  public static VoicePack get(@NonNull Context context, @NonNull String id)
  {
    if (BUILT_IN_ID.equals(id))
      return loadAsset(context, id);
    for (VoicePack pack : getAll(context))
      if (pack.id.equals(id))
        return pack;
    return null;
  }

  private static void addPack(@NonNull Map<String, VoicePack> packs, @Nullable VoicePack pack)
  {
    if (pack != null)
      packs.putIfAbsent(pack.id, pack);
  }

  @NonNull
  private static List<String> getAssetNames(@NonNull Context context)
  {
    final List<String> res = new ArrayList<>();
    try
    {
      final String[] names = context.getAssets().list(DIRECTORY);
      if (names == null)
        return res;
      for (String name : names)
      {
        final String[] files = context.getAssets().list(DIRECTORY + "/" + name);
        if (files != null && Arrays.asList(files).contains(VoicePack.CONFIG_FILE))
          res.add(name);
      }
    }
    catch (IOException e)
    {
      Logger.e(TAG, "Failed to list built-in voice packs", e);
    }
    return res;
  }

  @Nullable
  private static VoicePack loadAsset(@NonNull Context context, @NonNull String name)
  {
    try
    {
      return VoicePack.fromAssets(context, DIRECTORY + "/" + name);
    }
    catch (IOException | JSONException e)
    {
      Logger.e(TAG, "Failed to load the built-in voice pack " + name, e);
      return null;
    }
  }

  @Nullable
  private static VoicePack loadImported(@NonNull File directory)
  {
    try
    {
      return VoicePack.fromDirectory(directory);
    }
    catch (IOException | JSONException e)
    {
      Logger.e(TAG, "Failed to load the voice pack " + directory.getName(), e);
      return null;
    }
  }

  /**
   * Unpacks a zip file with voice.json in its root or in the only directory.
   * A pack with the same id is replaced.
   */
  @WorkerThread
  @NonNull
  public static VoicePack importZip(@NonNull Context context, @NonNull InputStream zip) throws IOException
  {
    final File root = getRoot(context);
    final File temporary = new File(root, TEMPORARY);
    delete(temporary);
    try
    {
      unzip(zip, temporary);

      File directory = temporary;
      if (!new File(directory, VoicePack.CONFIG_FILE).exists())
      {
        final File[] children = temporary.listFiles(File::isDirectory);
        if (children == null || children.length != 1)
          throw new IOException("There is no " + VoicePack.CONFIG_FILE);
        directory = children[0];
      }

      final VoicePack pack = VoicePack.fromDirectory(directory);
      if (BUILT_IN_ID.equals(pack.id))
        throw new IOException("The id is used by the built-in voice");
      final File target = new File(root, pack.id);
      delete(target);
      if (!directory.renameTo(target))
        throw new IOException("Can't save the voice pack");
      return VoicePack.fromDirectory(target);
    }
    catch (JSONException e)
    {
      throw new IOException("Incorrect " + VoicePack.CONFIG_FILE, e);
    }
    finally
    {
      delete(temporary);
    }
  }

  public static void remove(@NonNull Context context, @NonNull VoicePack pack)
  {
    if (!pack.isBuiltIn())
      delete(new File(getRoot(context), pack.id));
  }

  static void unzip(@NonNull InputStream input, @NonNull File directory) throws IOException
  {
    final String root = directory.getCanonicalPath() + File.separator;
    final byte[] buffer = new byte[64 * 1024];
    long unpacked = 0;
    int files = 0;
    try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(input)))
    {
      for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry())
      {
        final File file = new File(directory, entry.getName());
        // Files should not be written outside of the directory.
        if (!(file.getCanonicalPath() + File.separator).startsWith(root) || ++files > MAX_FILES)
          throw new IOException("Incorrect zip file");
        if (entry.isDirectory())
          continue;
        final File parent = file.getParentFile();
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs()))
          throw new IOException("Can't create a directory");
        try (OutputStream os = new FileOutputStream(file))
        {
          for (int size = zip.read(buffer); size >= 0; size = zip.read(buffer))
          {
            unpacked += size;
            if (unpacked > MAX_UNPACKED_SIZE)
              throw new IOException("The zip file is too large");
            os.write(buffer, 0, size);
          }
        }
      }
    }
  }

  static void delete(@NonNull File file)
  {
    final File[] children = file.listFiles();
    if (children != null)
      for (File child : children)
        delete(child);
    // noinspection ResultOfMethodCallIgnored
    file.delete();
  }
}
