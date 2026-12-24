package app.organicmaps.settings;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.sound.VoiceModel;
import app.organicmaps.sdk.sound.VoicePack;
import app.organicmaps.sdk.sound.VoicePacks;
import app.organicmaps.sdk.util.log.Logger;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Downloads and imports voices in background, even if the settings screen is closed.
 */
final class VoiceDownloads
{
  interface Listener
  {
    void onProgress(@NonNull VoiceModel model, int percent);
    void onModelFinished(@NonNull VoiceModel model, boolean success, boolean cancelled);
    void onPackImported(@Nullable VoicePack pack);
  }

  interface Source
  {
    @Nullable
    InputStream open() throws IOException;
  }

  private static final String TAG = VoiceDownloads.class.getSimpleName();
  private static final int TIMEOUT_MS = 20_000;

  private static final ExecutorService sExecutor = Executors.newSingleThreadExecutor();
  private static final Handler sHandler = new Handler(Looper.getMainLooper());

  @Nullable
  private static Listener sListener;
  @Nullable
  private static VoiceModel sModel;
  private static int sPercent;
  private static volatile boolean sCancelled;

  private VoiceDownloads() {}

  @MainThread
  static void setListener(@Nullable Listener listener)
  {
    sListener = listener;
  }

  @MainThread
  @Nullable
  static VoiceModel getCurrentModel()
  {
    return sModel;
  }

  @MainThread
  static int getPercent()
  {
    return sPercent;
  }

  static void cancel()
  {
    sCancelled = true;
  }

  @MainThread
  static void download(@NonNull Context context, @NonNull VoiceModel model)
  {
    if (sModel != null)
      return;
    final Context appContext = context.getApplicationContext();
    sModel = model;
    sPercent = 0;
    sCancelled = false;
    sExecutor.execute(() -> {
      boolean success = false;
      try
      {
        final int[] last = {0};
        model.download(appContext, bytes -> {
          final int percent = (int) (100 * bytes / model.getSize());
          if (percent == last[0])
            return;
          last[0] = percent;
          sHandler.post(() -> {
            sPercent = percent;
            if (sListener != null)
              sListener.onProgress(model, percent);
          });
        }, () -> sCancelled);
        success = true;
      }
      catch (IOException e)
      {
        Logger.e(TAG, "Failed to download the voice model", e);
      }
      final boolean result = success;
      sHandler.post(() -> {
        sModel = null;
        if (sListener != null)
          sListener.onModelFinished(model, result, sCancelled);
      });
    });
  }

  @MainThread
  static void importPack(@NonNull Context context, @NonNull Source source)
  {
    final Context appContext = context.getApplicationContext();
    sExecutor.execute(() -> {
      VoicePack pack = null;
      try (InputStream is = source.open())
      {
        if (is != null)
          pack = VoicePacks.importZip(appContext, is);
      }
      catch (IOException | RuntimeException e)
      {
        Logger.e(TAG, "Failed to import the voice pack", e);
      }
      final VoicePack result = pack;
      sHandler.post(() -> {
        if (sListener != null)
          sListener.onPackImported(result);
      });
    });
  }

  @NonNull
  static InputStream openUrl(@NonNull String url) throws IOException
  {
    final HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
    connection.setConnectTimeout(TIMEOUT_MS);
    connection.setReadTimeout(TIMEOUT_MS);
    if (connection.getResponseCode() != HttpURLConnection.HTTP_OK)
    {
      connection.disconnect();
      throw new IOException("HTTP " + connection.getResponseCode());
    }
    return connection.getInputStream();
  }
}
