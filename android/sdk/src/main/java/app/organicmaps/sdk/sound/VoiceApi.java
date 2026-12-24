package app.organicmaps.sdk.sound;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.annotation.NonNull;

/**
 * Settings of the user's OpenAI compatible server.
 * They are stored separately from other settings, because the key should not get to backups.
 */
public record VoiceApi(@NonNull String url, @NonNull String model, @NonNull String voice, @NonNull String key)
{
  private static final String FILE = "voice_api";

  @NonNull
  public static VoiceApi load(@NonNull Context context)
  {
    final SharedPreferences prefs = getPrefs(context);
    return new VoiceApi(prefs.getString("url", ""), prefs.getString("model", "tts-1"),
                        prefs.getString("voice", "alloy"), prefs.getString("key", ""));
  }

  public void save(@NonNull Context context)
  {
    getPrefs(context)
        .edit()
        .putString("url", url)
        .putString("model", model)
        .putString("voice", voice)
        .putString("key", key)
        .apply();
  }

  public boolean isConfigured()
  {
    return isCorrectUrl(url);
  }

  public static boolean isCorrectUrl(@NonNull String url)
  {
    return url.startsWith("https://") || url.startsWith("http://");
  }

  private static SharedPreferences getPrefs(@NonNull Context context)
  {
    return context.getSharedPreferences(FILE, Context.MODE_PRIVATE);
  }
}
