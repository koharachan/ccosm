package app.organicmaps.sdk.sound;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.annotation.WorkerThread;
import app.organicmaps.sdk.util.log.Logger;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

/**
 * Downloadable models for the offline speech synthesis.
 */
public enum VoiceModel
{
  /// MIT, https://github.com/myshell-ai/MeloTTS
  MELO("melo-zh-en", "MeloTTS (MIT)", "csukuangfj/vits-melo-tts-zh_en", 0,
       new Item("LICENSE", 1053, "88a50e5a02bbc2a5c2f084dc19da751aa97b1690f5fda76cd8005c8634d1ca70"),
       new Item("date.fst", 59154, "eb8aa079ae3cb81d8f4404992f39d61a0cb990947512b5b8d1e54d1f6980e718"),
       new Item("lexicon.txt", 6837671, "7236884b02435ac5d10cf69b4be40a61b45aa676b5300f0e412f185748fee528"),
       new Item("model.onnx", 170429550, "bf30582eb1b012250a35b1a4a80e7dfbcf8485e7bb9de0d95efbbeef0e4ad86d"),
       new Item("new_heteronym.fst", 21974, "ca14b2127e27baa571664e4bb791e143e7425f56a6bc29db08d74f97e6aa4e29"),
       new Item("number.fst", 64482, "743f402181fcfebf76cc2f0546b71fa26476e626fbe4e460fb7b4c3a7a8bd5bd"),
       new Item("phone.fst", 88630, "1ac2b6fa56b1442320c4de7db08353bab8963a2b57f365eebcdd3a2d3562f8d7"),
       new Item("tokens.txt", 655, "d18664a7e12bd7ea1022ddaf951e534e136815016c5a809d6b64156bffb4369d")),
  /// Apache-2.0, https://huggingface.co/hexgrad/Kokoro-82M-v1.1-zh, the same voice as the built-in one.
  KOKORO("kokoro-zh-en", "Kokoro-82M v1.1-zh (Apache-2.0)", "csukuangfj/kokoro-multi-lang-v1_1", 3,
         new Item("LICENSE", 11358, "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"),
         new Item("date-zh.fst", 59154, "eb8aa079ae3cb81d8f4404992f39d61a0cb990947512b5b8d1e54d1f6980e718"),
         new Item("lexicon-us-en.txt", 5956885, "7daaab53a181be9885b853a8582bf1838186317e5dadacbcef9c426d6fa0da14"),
         new Item("lexicon-zh.txt", 2120131, "fea060803db3e59193987f1a3436f56917bda09f3b3595b6588e46ae60cebf93"),
         new Item("model.onnx", 325561476, "99db0bc8fd0c5033d249fe922db16768b71b4a6b26cfd93d206fbf66c76efb5f"),
         new Item("number-zh.fst", 64482, "743f402181fcfebf76cc2f0546b71fa26476e626fbe4e460fb7b4c3a7a8bd5bd"),
         new Item("phone-zh.fst", 88630, "1ac2b6fa56b1442320c4de7db08353bab8963a2b57f365eebcdd3a2d3562f8d7"),
         new Item("tokens.txt", 1111, "931ab2df2400cd65d580a22402024c2347ced8ae9ea300e545144b1aacc48e14"),
         new Item("voices.bin", 53790720, "e64a5a581d8c2a350d848f51c3121657cd83aa07ed6109172177345874a7244c"));

  private static final String TAG = VoiceModel.class.getSimpleName();
  /// Checksums are verified, so it's safe to use mirrors. The second one is accessible in China.
  private static final String[] HOSTS = {"https://huggingface.co/", "https://hf-mirror.com/"};
  private static final int TIMEOUT_MS = 20_000;

  private record Item(String name, long size, String sha256) {}

  public final String id;
  public final String title;
  final int speaker;
  private final String mRepository;
  private final Item[] mItems;

  VoiceModel(String id, String title, String repository, int speaker, Item... items)
  {
    this.id = id;
    this.title = title;
    this.speaker = speaker;
    mRepository = repository;
    mItems = items;
  }

  @NonNull
  public File getDirectory(@NonNull Context context)
  {
    return new File(new File(context.getFilesDir(), "voice-models"), id);
  }

  public long getSize()
  {
    long size = 0;
    for (Item item : mItems)
      size += item.size;
    return size;
  }

  public boolean isDownloaded(@NonNull Context context)
  {
    // Files get their names only after the verification of checksums.
    for (Item item : mItems)
      if (new File(getDirectory(context), item.name).length() != item.size)
        return false;
    return true;
  }

  public void delete(@NonNull Context context)
  {
    VoicePacks.delete(getDirectory(context));
  }

  /**
   * Resumes an interrupted download.
   * @param progress gets the number of downloaded bytes.
   */
  @WorkerThread
  public void download(@NonNull Context context, @NonNull LongConsumer progress, @NonNull BooleanSupplier isCancelled)
      throws IOException
  {
    final File directory = getDirectory(context);
    if (!directory.isDirectory() && !directory.mkdirs())
      throw new IOException("Can't create " + directory);
    long done = 0;
    for (Item item : mItems)
    {
      final File file = new File(directory, item.name);
      if (file.length() != item.size)
        download(item, file, done, progress, isCancelled);
      done += item.size;
      progress.accept(done);
    }
  }

  private void download(Item item, File file, long done, LongConsumer progress, BooleanSupplier isCancelled)
      throws IOException
  {
    final File part = new File(file.getPath() + ".part");
    IOException error = null;
    for (String host : HOSTS)
    {
      try
      {
        fetch(host + mRepository + "/resolve/main/" + item.name, item, part, done, progress, isCancelled);
        if (!item.sha256.equals(sha256(part)))
        {
          VoicePacks.delete(part);
          throw new IOException("Wrong checksum of " + item.name);
        }
        if (!part.renameTo(file))
          throw new IOException("Can't save " + file);
        return;
      }
      catch (IOException e)
      {
        if (isCancelled.getAsBoolean())
          throw e;
        Logger.w(TAG, "Failed to download from " + host, e);
        error = e;
      }
    }
    throw error;
  }

  private static void fetch(String url, Item item, File part, long done, LongConsumer progress,
                            BooleanSupplier isCancelled) throws IOException
  {
    long size = part.length();
    if (size > item.size)
    {
      VoicePacks.delete(part);
      size = 0;
    }
    if (size == item.size)
      return;

    final HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
    try
    {
      connection.setConnectTimeout(TIMEOUT_MS);
      connection.setReadTimeout(TIMEOUT_MS);
      connection.setRequestProperty("Accept-Encoding", "identity");
      if (size > 0)
        connection.setRequestProperty("Range", "bytes=" + size + "-");
      final int code = connection.getResponseCode();
      if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL)
        throw new IOException("HTTP " + code);
      final boolean append = code == HttpURLConnection.HTTP_PARTIAL;
      if (!append)
        size = 0;
      try (InputStream is = connection.getInputStream(); OutputStream os = new FileOutputStream(part, append))
      {
        final byte[] buffer = new byte[64 * 1024];
        for (int read = is.read(buffer); read >= 0; read = is.read(buffer))
        {
          if (isCancelled.getAsBoolean())
            throw new IOException("Cancelled");
          os.write(buffer, 0, read);
          size += read;
          if (size > item.size)
            throw new IOException("Unexpected size of " + item.name);
          progress.accept(done + size);
        }
      }
    }
    finally
    {
      connection.disconnect();
    }
  }

  @NonNull
  private static String sha256(File file) throws IOException
  {
    try (InputStream is = new java.io.FileInputStream(file))
    {
      final MessageDigest digest = MessageDigest.getInstance("SHA-256");
      final byte[] buffer = new byte[64 * 1024];
      for (int size = is.read(buffer); size >= 0; size = is.read(buffer))
        digest.update(buffer, 0, size);
      final StringBuilder sb = new StringBuilder();
      for (byte b : digest.digest())
        sb.append(String.format(Locale.ROOT, "%02x", b));
      return sb.toString();
    }
    catch (NoSuchAlgorithmException e)
    {
      throw new IOException(e);
    }
  }
}
