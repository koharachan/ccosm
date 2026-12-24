package app.organicmaps.sdk.sound;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.MediaPlayer;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A voice described by voice.json, see tools/voice_pack/README.md for the format.
 * It may have recorded phrases ({@code clips}), own phrases for events ({@code lines}) and settings of a speech
 * synthesizer ({@code engine}) for texts which are not recorded.
 */
public class VoicePack
{
  public static final String CONFIG_FILE = "voice.json";
  static final int FORMAT = 1;

  public enum Event
  {
    SELECT,
    START,
    ARRIVE,
    RECALCULATE
  }

  private static final Random RANDOM = new Random();

  public final String id;
  public final String name;
  public final String author;
  public final String license;
  /// Internal code of the language, for example "zh-Hans".
  public final String language;
  /// "", "openai" or "sherpa".
  final String engineType;
  final JSONObject engine;

  private final Map<Event, List<String>> mLines = new HashMap<>();
  /// Normalized text to a path relative to the pack.
  private final Map<String, String> mClips = new HashMap<>();
  private int mMaxClipLength = 0;

  @Nullable
  private final String mAssetPath;
  @Nullable
  final File directory;

  private VoicePack(@NonNull String config, @Nullable String assetPath, @Nullable File directory) throws JSONException
  {
    mAssetPath = assetPath;
    this.directory = directory;

    final JSONObject json = new JSONObject(config);
    if (json.optInt("format", FORMAT) > FORMAT)
      throw new JSONException("Unsupported format of the voice pack");
    id = json.getString("id");
    if (!id.matches("[A-Za-z0-9_-]{1,64}"))
      throw new JSONException("Incorrect id of the voice pack");
    name = json.optString("name", id);
    author = json.optString("author");
    license = json.optString("license");
    language = json.optString("language", "zh-Hans");
    final JSONObject engineJson = json.optJSONObject("engine");
    engine = engineJson == null ? new JSONObject() : engineJson;
    engineType = engine.optString("type");

    final JSONObject lines = json.optJSONObject("lines");
    if (lines != null)
    {
      for (Event event : Event.values())
      {
        final JSONArray array = lines.optJSONArray(event.name().toLowerCase(java.util.Locale.ROOT));
        if (array == null)
          continue;
        final List<String> texts = new ArrayList<>();
        for (int i = 0; i < array.length(); i++)
          texts.add(array.getString(i));
        if (!texts.isEmpty())
          mLines.put(event, texts);
      }
    }

    final JSONObject clips = json.optJSONObject("clips");
    if (clips != null)
    {
      for (Iterator<String> it = clips.keys(); it.hasNext();)
      {
        final String text = it.next();
        final String path = clips.getString(text);
        final String key = normalize(text);
        if (key.isEmpty() || path.startsWith("/") || path.contains(".."))
          continue;
        mClips.put(key, path);
        mMaxClipLength = Math.max(mMaxClipLength, key.length());
      }
    }
  }

  @NonNull
  static VoicePack parse(@NonNull String config) throws JSONException
  {
    return new VoicePack(config, null, null);
  }

  @NonNull
  static VoicePack fromAssets(@NonNull Context context, @NonNull String path) throws IOException, JSONException
  {
    try (InputStream is = context.getAssets().open(path + "/" + CONFIG_FILE))
    {
      return new VoicePack(readText(is), path, null);
    }
  }

  @NonNull
  static VoicePack fromDirectory(@NonNull File directory) throws IOException, JSONException
  {
    try (InputStream is = new FileInputStream(new File(directory, CONFIG_FILE)))
    {
      return new VoicePack(readText(is), null, directory);
    }
  }

  @NonNull
  private static String readText(@NonNull InputStream is) throws IOException
  {
    final ByteArrayOutputStream os = new ByteArrayOutputStream();
    final byte[] buffer = new byte[8192];
    for (int size = is.read(buffer); size >= 0; size = is.read(buffer))
      os.write(buffer, 0, size);
    return new String(os.toByteArray(), StandardCharsets.UTF_8);
  }

  public boolean isBuiltIn()
  {
    return mAssetPath != null;
  }

  public boolean hasClips()
  {
    return !mClips.isEmpty();
  }

  /**
   * @return a random line for the event or null if it isn't configured.
   */
  @Nullable
  public String getLine(@NonNull Event event)
  {
    final List<String> lines = mLines.get(event);
    return lines == null ? null : lines.get(RANDOM.nextInt(lines.size()));
  }

  /**
   * Punctuation and spaces are not pronounced, so they don't matter for choosing of clips.
   */
  @NonNull
  static String normalize(@NonNull String text)
  {
    final StringBuilder sb = new StringBuilder(text.length());
    for (int i = 0; i < text.length(); i++)
    {
      final char c = text.charAt(i);
      if (Character.isLetterOrDigit(c))
        sb.append(Character.toLowerCase(c));
    }
    return sb.toString();
  }

  /**
   * @param allowGaps skips parts of the text without clips (names of streets, for example).
   * @return clips to play one after another or an empty list if the text can't be pronounced by clips.
   */
  @NonNull
  List<String> findClips(@NonNull String text, boolean allowGaps)
  {
    final String key = normalize(text);
    final int size = key.length();
    if (mClips.isEmpty() || size == 0)
      return Collections.emptyList();

    // The best way to cover the beginning of the text: the fewest skipped symbols, then the fewest clips.
    final int[] cost = new int[size + 1];
    final int[] from = new int[size + 1];
    final int skipCost = 1000;
    for (int end = 1; end <= size; end++)
    {
      cost[end] = cost[end - 1] + skipCost;
      from[end] = -1;
      for (int begin = Math.max(0, end - mMaxClipLength); begin < end; begin++)
      {
        if (cost[begin] + 1 < cost[end] && mClips.containsKey(key.substring(begin, end)))
        {
          cost[end] = cost[begin] + 1;
          from[end] = begin;
        }
      }
    }
    if (cost[size] >= skipCost && !allowGaps)
      return Collections.emptyList();

    final List<String> res = new ArrayList<>();
    for (int end = size; end > 0;)
    {
      if (from[end] < 0)
      {
        end--;
        continue;
      }
      res.add(mClips.get(key.substring(from[end], end)));
      end = from[end];
    }
    Collections.reverse(res);
    return res;
  }

  void setDataSource(@NonNull Context context, @NonNull MediaPlayer player, @NonNull String clip) throws IOException
  {
    if (mAssetPath == null)
    {
      player.setDataSource(new File(directory, clip).getAbsolutePath());
      return;
    }
    try (AssetFileDescriptor fd = context.getAssets().openFd(mAssetPath + "/" + clip))
    {
      player.setDataSource(fd.getFileDescriptor(), fd.getStartOffset(), fd.getLength());
    }
  }
}
