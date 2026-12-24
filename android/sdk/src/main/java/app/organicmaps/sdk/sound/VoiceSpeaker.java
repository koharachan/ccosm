package app.organicmaps.sdk.sound;

import android.content.Context;
import android.media.MediaPlayer;
import android.os.SystemClock;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.util.log.Logger;
import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pronounces texts by recorded phrases of a voice pack or by a synthesizer which makes audio files.
 */
final class VoiceSpeaker
{
  private static final String TAG = VoiceSpeaker.class.getSimpleName();
  /// Navigation phrases are misleading when they are said too late.
  private static final long MAX_DELAY_MS = 10_000;
  private static final long MAX_PLAYBACK_SEC = 60;
  private static final long MAX_CACHE_SIZE = 50L * 1024 * 1024;

  interface Listener
  {
    /// All the methods are called from a worker thread.
    void onStart();
    void onDone();
    /// @return true if the text will be pronounced in another way.
    boolean onNotSupported(@NonNull String text);
  }

  private interface Source
  {
    void set(@NonNull MediaPlayer player) throws IOException;
  }

  private final Context mContext;
  private final VoicePack mPack;
  @Nullable
  private final SpeechSynthesizer mSynthesizer;
  private final Listener mListener;
  private final File mCache;
  private final ExecutorService mExecutor = Executors.newSingleThreadExecutor();
  private final AtomicInteger mGeneration = new AtomicInteger();
  private volatile CountDownLatch mPlayback;
  private volatile float mVolume = 1.0f;

  VoiceSpeaker(@NonNull Context context, @NonNull VoicePack pack, @Nullable SpeechSynthesizer synthesizer,
               @NonNull Listener listener)
  {
    mContext = context;
    mPack = pack;
    mSynthesizer = synthesizer;
    mListener = listener;
    mCache = new File(context.getCacheDir(), "speech");
  }

  void setVolume(float volume)
  {
    mVolume = volume;
  }

  void speak(@NonNull String text)
  {
    final int generation = mGeneration.get();
    final long time = SystemClock.elapsedRealtime();
    mExecutor.execute(() -> {
      if (generation != mGeneration.get() || SystemClock.elapsedRealtime() - time > MAX_DELAY_MS)
        return;
      mListener.onStart();
      try
      {
        speakSync(text, generation, time);
      }
      finally
      {
        mListener.onDone();
      }
    });
  }

  private void speakSync(@NonNull String text, int generation, long time)
  {
    if (playClips(mPack.findClips(text, false), generation))
      return;

    if (mSynthesizer != null)
    {
      try
      {
        final File file = synthesize(mSynthesizer, fixNumbers(text));
        if (SystemClock.elapsedRealtime() - time < MAX_DELAY_MS)
          play(player -> player.setDataSource(file.getAbsolutePath()), generation);
        return;
      }
      catch (IOException e)
      {
        Logger.e(TAG, "Failed to synthesize the speech", e);
      }
    }

    if (mListener.onNotSupported(text))
      return;
    // It's better to say "Turn right" without a name of the street than nothing.
    playClips(mPack.findClips(text, true), generation);
  }

  private boolean playClips(@NonNull List<String> clips, int generation)
  {
    boolean played = false;
    for (String clip : clips)
    {
      try
      {
        play(player -> mPack.setDataSource(mContext, player, clip), generation);
        played = true;
      }
      catch (IOException e)
      {
        Logger.e(TAG, "Failed to play " + clip, e);
      }
    }
    return played;
  }

  private void play(@NonNull Source source, int generation) throws IOException
  {
    if (generation != mGeneration.get())
      return;
    final CountDownLatch playback = new CountDownLatch(1);
    mPlayback = playback;
    final MediaPlayer player = new MediaPlayer();
    try
    {
      player.setAudioAttributes(AudioFocusManager.AUDIO_ATTRIBUTES);
      source.set(player);
      player.setVolume(mVolume, mVolume);
      player.setOnCompletionListener(mp -> playback.countDown());
      player.setOnErrorListener((mp, what, extra) -> {
        playback.countDown();
        return true;
      });
      player.prepare();
      player.start();
      playback.await(MAX_PLAYBACK_SEC, TimeUnit.SECONDS);
    }
    catch (IllegalStateException e)
    {
      throw new IOException(e);
    }
    catch (InterruptedException e)
    {
      Thread.currentThread().interrupt();
    }
    finally
    {
      mPlayback = null;
      player.release();
    }
  }

  @NonNull
  private File synthesize(@NonNull SpeechSynthesizer synthesizer, @NonNull String text) throws IOException
  {
    final File file = new File(mCache, hash(synthesizer.getKey() + "|" + text));
    if (file.isFile())
    {
      // noinspection ResultOfMethodCallIgnored
      file.setLastModified(System.currentTimeMillis());
      return file;
    }
    if (!mCache.isDirectory() && !mCache.mkdirs())
      throw new IOException("Can't create " + mCache);
    final File temporary = new File(mCache, "new.wav");
    synthesizer.synthesize(text, temporary);
    if (!temporary.renameTo(file))
      throw new IOException("Can't rename " + temporary);
    trimCache();
    return file;
  }

  private void trimCache()
  {
    final File[] files = mCache.listFiles();
    if (files == null)
      return;
    Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
    long size = 0;
    for (int i = 0; i < files.length; i++)
    {
      size += files[i].length();
      if (i > 0 && size > MAX_CACHE_SIZE)
        VoicePacks.delete(files[i]);
    }
  }

  @NonNull
  private static String hash(@NonNull String text)
  {
    try
    {
      final byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
      return new BigInteger(1, digest).toString(16);
    }
    catch (NoSuchAlgorithmException e)
    {
      throw new IllegalStateException(e);
    }
  }

  /// A counted "2" is pronounced as "liǎng" instead of "èr" in Chinese.
  @NonNull
  static String fixNumbers(@NonNull String text)
  {
    return text.replaceAll("(?<![第\\d])2(?=[条條])", "两");
  }

  void stop()
  {
    mGeneration.incrementAndGet();
    final CountDownLatch playback = mPlayback;
    if (playback != null)
      playback.countDown();
  }

  void release()
  {
    stop();
    if (mSynthesizer != null)
      mExecutor.execute(mSynthesizer::release);
    mExecutor.shutdown();
  }
}
